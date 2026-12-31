package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.AuditRecorder;
import com.coding.common.audit.AuditTrail;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppReleaseRequest.BuildArtifact;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** 仅在构建归档成功后提交一次应用发布。构建状态、发布状态分开记录。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipelineAutoDeployService {

    /**
     * 流水线节点与应用服务的对应关系。
     *
     * @param nodeId 节点标识
     * @param serviceKey 自动部署的目标服务键
     */
    @Schema(name = "PipelineAutoDeployBinding", description = "流水线构建节点与自动部署服务的绑定关系")
    public record Binding(
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "自动部署的目标服务键") String serviceKey) {}

    /**
     * 一次运行只发起一次应用发布。保留旧客户端、历史记录和升级前尚未归档的单服务请求。
     *
     * @param appId 应用标识
     * @param targets 部署目标列表
     * @param nodeId 节点标识
     * @param serviceKey 兼容旧版的单服务键
     * @param note 部署备注
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "PipelineAutoDeployTarget", description = "流水线自动发布的目标应用与服务配置")
    public record Target(
            @Schema(description = "应用标识") String appId,
            @Schema(description = "部署目标列表") List<Binding> targets,
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "兼容旧版的单服务键") String serviceKey,
            @Schema(description = "部署备注") String note) {
        /**
         * 按单服务形式绑定流水线镜像节点和应用服务。解析部署目标时转换为一条绑定，不同时传入多服务列表。
         *
         * @param nodeId 产出镜像的流水线节点标识
         * @param appId 接收该镜像的应用标识
         * @param serviceKey 待更新的应用服务键
         */
        public Target(String nodeId, String appId, String serviceKey) {
            this(appId, null, nodeId, serviceKey, null);
        }

        List<Binding> bindings() {
            if (note != null && note.length() > ReleaseNotes.SUPPLEMENT_MAX) {
                throw error("补充说明不能超过 " + ReleaseNotes.SUPPLEMENT_MAX + " 个字符");
            }
            if (targets != null && (nodeId != null || serviceKey != null)) {
                throw error("自动部署不能同时指定单服务和多服务参数");
            }
            List<Binding> items = targets != null ? targets : List.of(new Binding(nodeId, serviceKey));
            if (!StringUtils.hasText(appId) || items.isEmpty()) {
                throw error("请选择自动部署的应用和至少一个服务");
            }
            HashSet<String> seen = new HashSet<String>();
            for (Binding item : items) {
                if (item == null || !StringUtils.hasText(item.nodeId()) || !StringUtils.hasText(item.serviceKey())) {
                    throw error("每个自动部署的服务都要指定镜像节点");
                }
                if (!seen.add(item.serviceKey())) {
                    throw error("自动部署的服务重复：" + item.serviceKey());
                }
            }
            return items;
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KEY = "platform:pipeline:deploy:cred:";
    private static final String EXPIRED = "自动部署凭据已失效，请重新登录后从构建产物手动发布";

    private final PlatformPipelineRunMapper runs;
    private final PlatformApplicationMapper apps;
    private final PlatformAppExecutionMapper executions;
    private final AppReleaseService releases;
    private final CredentialService credentials;
    private final PermissionClosureService permissions;
    private final AuthContext auth;
    @Value("${jwt.data-key:data}")
    private String dataKey = "data";
    private final JwtDecoder decoder;
    private final StringRedisTemplate redis;
    private final AuditRecorder audit;
    private final AtomicBoolean scanning = new AtomicBoolean();

    /** 触发方只有流水线运行权限时，不能通过代发绕过应用发布权限。 */
    public void prepare(PlatformPipelineRun run, Target target) {
        if (target == null) {
            return;
        }
        // 复核当前身份与流水线触发人一致，且仍有目标应用的发布权限。
        authorize(run);
        // 保存本次镜像节点和目标服务的对应关系，供后续解析仓库。
        List<Binding> bindings = target.bindings();
        // 按运行所属租户读取目标应用，随后还要核对集群和命名空间一致。
        PlatformApplication app = AppGuard.require(apps, target.appId(), run.getTenantId());
        if (!Objects.equals(run.getTenantId(), app.getTenantId())
                || !Objects.equals(run.getClusterId(), app.getClusterId())
                || !Objects.equals(run.getNamespace(), app.getNamespace())) {
            throw error("自动部署仅支持同一租户、集群和命名空间的应用");
        }
        if (!StringUtils.hasText(app.getAllocationId())
                || !StringUtils.hasText(app.getNamespaceUid())) {
            throw error("缺少原空间分配信息，无法安排自动部署");
        }
        // 解析绑定节点的镜像仓库，校验自动部署目标并记录此时的线上发布号。
        int live = releases.checkAutomaticTargets(app, repositories(run, bindings));

        // 与应用发布执行器一样，只在 Redis 临时委托当前身份，绝不写入运行快照或数据库。
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)
                || jwt.getExpiresAt() == null) {
            throw error(EXPIRED);
        }
        Duration ttl = Duration.between(Instant.now(), jwt.getExpiresAt());
        if (ttl.toMillis() <= 0) {
            throw error(EXPIRED);
        }
        try {
            PlatformAuditLog origin = new PlatformAuditLog();
            origin.setTenantId(run.getTenantId());
            // 结合当前认证与租户身份记录触发时的访问方式，供异步部署审计使用。
            AuditTrail.mode(origin, authentication, auth.hatTenantId());
            // 将授权、分配标识和线上版本按运行名临时保存，过期时间不超过原令牌剩余寿命。
            redis.opsForValue().set(KEY + run.getRunName(), JSON.createObjectNode()
                    .put("viewType", origin.getViewType()).put("accessMode", origin.getAccessMode())
                    .put("requestId", AuditTrail.validId(AuditTrail.requestId()))
                    .put("allocation", app.getAllocationId()).put("namespaceUid", app.getNamespaceUid())
                    .put("live", live).put("token", jwt.getTokenValue()).toString(), ttl);
        } catch (RuntimeException e) {
            throw error("暂时无法保存自动部署凭据，请稍后重试");
        }
        run.setDeployStatus("WAITING");
    }

    /** 自动部署前置条件未满足时报告的拒绝原因。 */
    private static final class DeployDenied extends CloudPlatformException {
        DeployDenied(String reason) { super(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, reason); }
    }

    private void authorize(PlatformPipelineRun run) {
        TokenUserInfo user = auth.current();
        String tenant = auth.hatTenantId();
        // 自动部署前复核流水线触发者的身份，拒绝沿用失效账号。
        if (user == null || !Objects.equals(user.getUsername(), run.getTriggeredBy())
                || (user.getTenantInfo() != null && (tenant == null || !tenant.equals(run.getTenantId())))
                || !permissions.permissions(user.getUsername(), tenant).contains("tenant:application:write")) {
            throw new DeployDenied("自动部署需要当前租户的应用发布权限");
        }
    }

    /** 同一仓库连接只查一次，同一个镜像节点可部署给多个使用该镜像的服务。 */
    private Map<String, String> repositories(PlatformPipelineRun run, List<Binding> bindings) {
        HashSet<String> selected = new HashSet<String>();
        bindings.forEach(binding -> selected.add(binding.nodeId()));
        Map<String, PipelineConnectionRef> registries = new HashMap<>();
        Map<String, String> byNode = new HashMap<>();
        for (JsonNode node : JSON.readTree(run.getCanvasJson()).path("nodes")) {
            String id = node.path("id").asString("");
            if (!selected.contains(id) || !"image".equals(node.path("type").asString(""))) {
                continue;
            }
            JsonNode config = node.path("config");
            String repo = config.path("imageName").asString("").trim();
            String connection = config.path("registryConnectionId").asString("").trim();
            PipelineConnectionRef registry = registries.computeIfAbsent(connection,
                    key -> credentials.endpointOnlyRef(key, null, auth.hatTenantId()));
            String project = registry.missingProjectFor(repo);
            byNode.put(id, registry.host() + "/" + (project == null ? repo : project + "/" + repo));
        }
        Map<String, String> byService = new LinkedHashMap<>();
        for (Binding binding : bindings) {
            if (!byNode.containsKey(binding.nodeId())) {
                throw error("服务 " + binding.serviceKey() + " 的镜像节点不存在");
            }
            byService.put(binding.serviceKey(), byNode.get(binding.nodeId()));
        }
        return byService;
    }

    /** 清理流水线自动部署关联信息。 */
    public void forget(String runName) {
        try {
            redis.delete(KEY + runName);
        } catch (RuntimeException e) {
            log.warn("自动部署 {} 临时凭据未清理，等待 TTL 到期", runName);
        }
    }

    /** 发布校验可能调集群接口，不能阻塞应用发布执行器的调度线程。 */
    @Scheduled(fixedDelayString = "${platform.pipeline.deploy-delay-ms:3000}")
    void tick() {
        // 以原子标记避免同一实例重复启动扫描，这里只约束当前进程。
        if (!scanning.compareAndSet(false, true)) {
            return;
        }
        Thread.startVirtualThread(() -> {
            // 扫描异常结束也要复位标记，避免阻塞下一轮调度。
            try {
                for (PlatformPipelineRun run : runs.listPendingDeployments()) {
                    // 一条记录出错只跳过该次推进，后面的运行仍按原顺序处理。
                    advanceSafely(run);
                }
            } catch (RuntimeException e) {
                log.warn("查询待部署流水线失败，原因 {}", e.getClass().getSimpleName());
            } finally {
                scanning.set(false);
            }
        });
    }

    /** 隔离单次推进的运行时异常，日志仅记录运行名和异常类型。 */
    private void advanceSafely(PlatformPipelineRun run) {
        try {
            advance(run);
        } catch (RuntimeException e) {
            log.warn("同步自动部署状态失败，运行 {}，原因 {}", run.getRunName(), e.getClass().getSimpleName());
        }
    }

    /** 根据当前运行的制品和关联应用推进自动部署。 */
    void advance(PlatformPipelineRun candidate) {
        // 失败记录若已关联发布执行，继续跟踪原执行。该执行恢复运行时，部署状态也会回到 DEPLOYING。
        if ("DEPLOYING".equals(candidate.getDeployStatus())
                || ("FAILED".equals(candidate.getDeployStatus()) && candidate.getDeployExecutionId() != null)) {
            followExecution(candidate);
            return;
        }
        if (!"WAITING".equals(candidate.getDeployStatus()) || "RUNNING".equals(candidate.getStatus())) {
            return;
        }
        if (!"SUCCEEDED".equals(candidate.getStatus())) {
            runs.updateDeployment(candidate.getId(), "WAITING", "SKIPPED", "构建未成功，已跳过自动部署", null);
            forget(candidate.getRunName());
            return;
        }
        PlatformPipelineRun run = runs.selectById(candidate.getId());
        if (run == null || !"WAITING".equals(run.getDeployStatus()) || !"SUCCEEDED".equals(run.getStatus())) {
            return;
        }
        try {
            deploy(run);
        } catch (RuntimeException e) {
            String message = e instanceof CloudPlatformException ? e.getMessage()
                    : "自动部署未能启动，请从构建产物手动发布";
            if (message != null && message.length() > 500) {
                message = message.substring(0, 500);
            }
            // 授权或归属校验抛出 DeployDenied 时记为跳过，其他启动异常记为失败。
            runs.updateDeployment(run.getId(), "WAITING", e instanceof DeployDenied ? "SKIPPED" : "FAILED", message, null);
            log.warn("自动部署未启动，运行 {}，原因 {}", run.getRunName(), e.getClass().getSimpleName());
        }
        forget(run.getRunName());
    }

    /** 根据流水线运行结果触发关联应用部署。 */
    private void deploy(PlatformPipelineRun run) {
        Target target = JSON.treeToValue(JSON.readTree(run.getParametersJson()).path("autoDeploy"), Target.class);
        String delegation = redis.opsForValue().get(KEY + run.getRunName());
        if (delegation == null) {
            throw error(EXPIRED);
        }
        JsonNode data = JSON.readTree(delegation);
        Jwt jwt;
        try {
            jwt = decoder.decode(data.path("token").asString(""));
        } catch (JwtException e) {
            throw error(EXPIRED);
        }
        // 过期时间缺失和已到期都不能作为继续部署的有效凭据。
        if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())) {
            throw error(EXPIRED);
        }

        // 后台执行前用保存的令牌重建身份，重新检查发起人的权限和应用当前所在的空间。
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new PlatformJwtAuthenticationConverter(dataKey, permissions).convert(jwt));
        SecurityContextHolder.setContext(context);
        // 部署身份只用于本次操作，退出时恢复原安全上下文。
        try {
            // 按运行记录复核触发用户、租户上下文和应用写权限，拒绝沿用已失效的授权。
            authorize(run);
            PlatformApplication app = apps.selectAccessibleById(target.appId(), run.getTenantId());
            // 再次核对应用与流水线的租户、集群和命名空间，防止旧运行部署到新分配。
            if (app == null || !Objects.equals(run.getTenantId(), app.getTenantId())
                    || !Objects.equals(run.getClusterId(), app.getClusterId())
                    || !Objects.equals(run.getNamespace(), app.getNamespace())
                    || !data.hasNonNull("allocation") || !data.hasNonNull("namespaceUid")
                    || !data.path("allocation").asString().equals(app.getAllocationId())
                    || !data.path("namespaceUid").asString().equals(app.getNamespaceUid())) {
                throw new DeployDenied("应用或原命名空间分配已变更，已跳过自动部署");
            }
            List<BuildArtifact> artifacts = target.bindings().stream()
                    .map(item -> new BuildArtifact(run.getRunName(), item.nodeId(), item.serviceKey()))
                    .toList();
            AppReleaseService.AutomaticRelease automatic = new AppReleaseService.AutomaticRelease(data.path("live").asInt(), target.note(), executionId -> {
                // 与应用发布使用同一事务。多个实例即使都读到 WAITING，也只有一个可以提交。
                if (executionId == null || runs.updateDeployment(run.getId(), "WAITING", "DEPLOYING",
                        "已提交应用发布", executionId) != 1) {
                    throw error("自动部署已处理或运行已删除");
                }
            });
            K8sServerGateway.runAs("Bearer " + jwt.getTokenValue(), () -> {
                Long id = releases.createAutomatic(target.appId(), run.getTriggeredBy(), run.getTenantId(), artifacts, automatic);
                // 自动发布不经过 HTTP 发布入口。事务成功后补写一条真实提交记录，供后台执行按 ID 关联。
                PlatformAuditLog row = new PlatformAuditLog();
                row.setOccurredAt(new Date());
                row.setAction(AuditAction.APPLICATION_AUTO_SUBMIT);
                row.setResult("SUCCESS");
                row.setTargetName(app.getId());
                row.setActorUsername(run.getTriggeredBy());
                row.setTenantId(app.getTenantId());
                row.setClusterId(app.getClusterId());
                row.setNamespace(app.getNamespace());
                row.setViewType(data.path("viewType").asString(null));
                row.setAccessMode(data.path("accessMode").asString(null));
                row.setRequestId(AuditTrail.validId(data.path("requestId").asString(null)));
                row.setExecutionId(String.valueOf(id));
                row.setExecutionIdentity("NONE");
                audit.record(row);
            });
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private void followExecution(PlatformPipelineRun run) {
        Long id = run.getDeployExecutionId();
        PlatformAppExecution execution = id == null ? null : executions.selectById(id);
        if (execution == null) {
            runs.updateDeployment(run.getId(), "DEPLOYING", "FAILED", "发布执行记录不存在", id);
        } else if ("SUCCESS".equals(execution.getStatus())) {
            runs.updateDeployment(run.getId(), run.getDeployStatus(), "SUCCEEDED", "发布成功，版本 " + execution.getReleaseNo(), id);
        } else if ("FAILED".equals(run.getDeployStatus())
                && ("PENDING".equals(execution.getStatus()) || "RUNNING".equals(execution.getStatus()))) {
            runs.updateDeployment(run.getId(), "FAILED", "DEPLOYING", "已继续应用发布", id);
        } else if ("FAILED".equals(execution.getStatus()) || "INTERRUPTED".equals(execution.getStatus())) {
            String reason = "FAILED".equals(execution.getStatus()) ? "发布失败" : "发布已中断";
            runs.updateDeployment(run.getId(), "DEPLOYING", "FAILED", reason + "，请到应用发布记录查看", id);
        }
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, message);
    }
}
