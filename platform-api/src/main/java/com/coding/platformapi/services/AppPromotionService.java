package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.data.mapper.system.*;
import com.coding.data.models.system.*;
import com.coding.platformapi.app.*;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.k8s.K8sServerUnauthorizedException;
import com.coding.platformapi.models.AppPromotionRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;

/** 从源环境快照生成晋级预览和执行计划，核对目标环境的依赖与发布条件。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppPromotionService {
    private final PlatformApplicationMapper apps;
    private final PlatformAppReleaseMapper releases;
    private final PlatformAppServiceMapper services;
    private final PlatformAppDependencyMapper deps;
    private final AppReleaseService releaseService;
    private final AppReleasePipeline pipeline;
    private final AppDependencyService dependencies;
    private final AppFeatureGate gate;
    private final K8sAppClient client;

    /**
     * 目标应用及所在集群。
     *
     * @param appId 应用标识
     * @param name 目标名称
     * @param displayName 目标显示名称
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param liveReleaseNo 当前线上版本号
     */
    @Schema(name = "AppPromotionTarget", description = "晋级目标应用及其所在集群与线上版本")
    public record Target(
            @Schema(description = "应用标识") String appId,
            @Schema(description = "目标名称") String name,
            @Schema(description = "目标显示名称") String displayName,
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "当前线上版本号") Integer liveReleaseNo) {}
    /**
     * 关联镜像、摘要和来源运行的制品。
     *
     * @param key 服务键
     * @param image 构建镜像
     * @param digest 镜像摘要
     * @param runName 流水线运行名称
     */
    @Schema(description = "应用晋级关联的镜像制品与来源运行")
    public record Artifact(
            @Schema(description = "服务键") String key,
            @Schema(description = "构建镜像") String image,
            @Schema(description = "镜像摘要") String digest,
            @Schema(description = "流水线运行名称") String runName) {}
    /**
     * 晋级时可选择的目标与服务。
     *
     * @param targets 可选晋级目标
     * @param services 可选服务
     */
    @Schema(description = "应用晋级可选的目标应用与服务")
    public record Options(
            @Schema(description = "可选晋级目标") List<Target> targets,
            @Schema(description = "可选服务") List<Artifact> services) {}
    /**
     * 包含目标在用版本与预览令牌的晋级预览。
     *
     * @param targetLiveReleaseNo 目标应用线上版本号
     * @param previewToken 预览校验令牌
     * @param services 服务变更明细
     * @param dependencyKeys 依赖键
     * @param pendingKeys 待发布项的键
     * @param problems 阻断晋级的问题
     * @param warnings 晋级警告
     */
    @Schema(name = "AppPromotionPreview", description = "应用晋级前的服务变更、依赖与校验结果")
    public record Preview(
            @Schema(description = "目标应用线上版本号") int targetLiveReleaseNo,
            @Schema(description = "预览校验令牌") String previewToken,
            @Schema(description = "服务变更明细") List<AppPromotionPlan.ServiceChange> services,
            @Schema(description = "依赖键") List<String> dependencyKeys,
            @Schema(description = "待发布项的键") List<String> pendingKeys,
            @Schema(description = "阻断晋级的问题") List<String> problems,
            @Schema(description = "晋级警告") List<String> warnings) {}

    /**
     * 同租户可选目标和历史发布镜像。
     *
     * @param request 用于选择晋级来源的应用标识和成功发布号
     * @param tenantId 租户标识
     */
    public Options options(AppPromotionRequest request, String tenantId) {
        // 检查来源应用归属，只有已绑定租户的应用可以提供晋级来源。
        PlatformApplication source = sourceApp(request.appId(), tenantId);
        // 读取指定的成功发布快照，供列出该版本可晋级的镜像。
        AppSnapshot snapshot = sourceSnapshot(source, request.releaseNo());
        // 目标只允许同租户下已有线上版本且未在删除的其他应用。
        List<Target> targets = apps.selectByTenant(source.getTenantId(), null).stream()
                .filter(t -> Objects.equals(t.getTenantId(), source.getTenantId()) && !source.getId().equals(t.getId()))
                .filter(t -> t.getLiveReleaseNo() != null && t.getLiveReleaseNo() > 0 && !"DELETING".equals(t.getStatus()))
                .map(t -> new Target(t.getId(), t.getName(), t.getDisplayName(), t.getClusterId(), t.getNamespace(),
                        t.getLiveReleaseNo())).toList();
        List<Artifact> images = snapshot.services().entrySet().stream().map(entry -> {
            Map<String,Object> desired = entry.getValue();
            String run = desired.get("buildSource") instanceof Map<?,?> m && m.get("runName") instanceof String name
                    ? name : null;
            return new Artifact(entry.getKey(), AppServiceDesired.image(desired), AppPromotionPlan.digest(desired), run);
        }).toList();
        return new Options(targets, images);
    }

    private PlatformApplication sourceApp(String appId, String tenantId) {
        PlatformApplication source = AppGuard.require(apps, appId, tenantId);
        if (source.getTenantId() == null || source.getTenantId().isBlank()) {
            throw error("请先为来源应用绑定租户");
        }
        return source;
    }

    private AppSnapshot sourceSnapshot(PlatformApplication source, Integer no) {
        PlatformAppRelease release = no == null ? null : releases.selectByNo(source.getId(), no);
        if (release == null || !"DEPLOYED".equals(release.getStatus())) {
            throw error("请选择已成功上线的来源发布");
        }
        AppSnapshot snapshot = AppSnapshot.parse(release.getSnapshotJson());
        if (snapshot.services().isEmpty()) {
            throw error("来源发布没有可晋级的服务");
        }
        return snapshot;
    }

    /**
     * 选定的来源、目标及服务绑定。
     *
     * @param target 晋级目标
     * @param source 来源应用快照
     * @param keys 选中的服务键
     * @param bindings 环境绑定关系
     * @param requestHash 请求内容哈希
     */
    private record Selection(PlatformApplication target, AppSnapshot source, List<String> keys,
                             Map<String,List<Map<String,Object>>> bindings, String requestHash) {}

    /** 解析本次环境晋级选择的内容。 */
    private Selection selection(AppPromotionRequest r, String tenantId) {
        PlatformApplication source = sourceApp(r.appId(), tenantId);
        PlatformApplication target = AppGuard.require(apps, r.targetAppId(), source.getTenantId());
        if (!Objects.equals(target.getTenantId(), source.getTenantId()) || Objects.equals(source.getId(), target.getId())) {
            throw error("请选择同一租户的其他目标应用");
        }
        if ("DELETING".equals(target.getStatus())) {
            throw error("目标应用正在删除");
        }
        List<String> keys = r.serviceKeys() == null ? List.of() : r.serviceKeys().stream()
                .filter(Objects::nonNull).distinct().sorted().toList();
        // 请求指纹与 JSON 对象字段顺序无关。对已有快照的重试也必须匹配原服务和绑定。
        Map<String,List<Map<String,Object>>> bindings = new TreeMap<>();
        if (r.envBindings() != null) {
            r.envBindings().forEach((key, rows) -> {
                if (key == null || rows == null || rows.stream().anyMatch(Objects::isNull)) {
                    throw error("环境变量绑定格式错误");
                }
                bindings.put(key, rows.stream().map(m -> (Map<String,Object>) new TreeMap<>(m)).toList());
            });
        }
        AppSnapshot snapshot = sourceSnapshot(source, r.releaseNo());
        return new Selection(target, snapshot, keys, bindings, hash(List.of(source.getId(), r.releaseNo(),
                target.getId(), keys, bindings)));
    }

    /**
     * 计算晋级计划所需的当前发布和依赖状态。
     *
     * @param live 线上应用快照
     * @param rows 服务记录
     * @param dependencies 依赖记录
     * @param maxReleaseNo 最大发布版本号
     * @param token 状态校验令牌
     */
    private record State(AppSnapshot live, List<PlatformAppService> rows, List<PlatformAppDependency> dependencies,
                         int maxReleaseNo, String token) {}

    private State state(PlatformApplication target, String requestHash, boolean lockRows) {
        String appId = target.getId();
        // 生成预览时普通读取服务草稿，提交事务复核时加行锁。
        List<PlatformAppService> rows = lockRows ? services.selectByAppForUpdate(appId) : services.selectByApp(appId);
        // 依赖记录与服务草稿采用相同的加锁方式，防止复核后绑定关系被修改。
        List<PlatformAppDependency> current = lockRows ? deps.selectByAppForUpdate(appId) : deps.selectByApp(appId);
        // 获取目标应用的线上基线，晋级只替换选定服务的内容。
        AppSnapshot live = releaseService.liveSnapshot(target);
        // 最新发布号也参与预览校验，失败或中断的发布同样可能占用版本号。
        int max = Objects.requireNonNullElse(releases.selectMaxNo(appId), 0);
        List<?> rowVersions = rows.stream().map(r -> Arrays.asList(r.getId(), r.getServiceKey(), r.getVersion(),
                r.getPendingDelete())).toList();
        // 预览令牌覆盖目标发布号、草稿版本和依赖配置。提交时重新计算，检测预览后的变化。
        String token = hash(Arrays.asList(requestHash, target.getClusterId(), target.getNamespace(), target.getStatus(),
                target.getLiveReleaseNo(), target.getSettingsVersion(), max, rowVersions,
                new AppSnapshot(Map.of(), current).toJson()));
        return new State(live, rows, current, max, token);
    }

    /**
     * 预览目标环境镜像与绑定，校验和试渲染。
     *
     * @param request 晋级来源、目标应用、服务选择及绑定方案
     * @param tenantId 租户标识
     */
    public Preview preview(AppPromotionRequest request, String tenantId) {
        // 核对来源、目标和服务选择，并将本次绑定方案纳入请求摘要。
        Selection selected = selection(request, tenantId);
        // 预览阶段不加写锁，记录目标应用的当前版本和依赖状态。
        State state = state(selected.target(), selected.requestHash(), false);
        // 先按目标环境的配置生成计划，再检查依赖、组件能力和试渲染结果。
        return preflight(selected, state, plan(selected, state), false);
    }

    private AppPromotionPlan plan(Selection s, State state) {
        return AppPromotionPlan.build(s.source(), state.live(), state.rows(), s.keys(), s.bindings(), state.dependencies());
    }

    /** 在晋级前核对目标环境的资源与依赖条件。 */
    private Preview preflight(Selection selected, State state, AppPromotionPlan plan, boolean submitting) {
        PlatformApplication target = selected.target();
        List<String> problems = new ArrayList<>(plan.problems());
        List<String> warnings = new ArrayList<>();
        // 对比目标线上依赖和当前绑定，识别尚未发布的连接变更。
        Set<String> changedAddresses = AppPending.changedDependencies(state.live().dependencies(), state.dependencies());
        List<String> pending = new ArrayList<>();
        // 应用设置单独判断是否待发布，晋级不会自动带入这些草稿修改。
        if (!AppPending.changedFields(state.live().app(), AppSnapshot.parseMap(target.getSettingsJson())).isEmpty()) {
            pending.add(AppSettings.KEY);
        }
        // 将连接变更纳入服务差异计算，一并列出受影响的目标服务。
        AppPending.compute(state.live().services(), state.rows(), changedAddresses)
                .forEach(change -> pending.add(change.key()));
        try {
            // 目标应用若已有正在运行的发布，本次晋级不能继续。
            releaseService.requireNoRunningExecution(target.getId());
            if (problems.isEmpty()) {
                // 只核对下一版实际引用的依赖，未发布的连接变更仍按线上配置处理。
                List<PlatformAppDependency> referenced = AppReleasePipeline.referencedDependencies(plan.next());
                checkTargetBindings(referenced, state.dependencies(), changedAddresses, problems, warnings);
                // 对比目标上线前后的能力需求，按本次选中的服务区分阻断项和告警。
                AppFeatureGate.Report report = gate.release(target, state.live(), plan.next(), selected.keys());
                problems.addAll(report.problems());
                warnings.addAll(report.warnings());
                // 引用实例未就绪会阻止晋级。
                problems.addAll(dependencies.notReady(referenced));
                // 降级实例只产生提示，不单独阻断试渲染。
                warnings.addAll(dependencies.degraded(referenced));
                // 继续收集发布校验结果，所有阻断项都为空时才执行试渲染。
                checkPromotionRelease(selected, state, plan, submitting, problems, warnings);
            }
        } catch (RuntimeException ex) {
            if (submitting && ex instanceof CloudPlatformException denied) {
                throw denied;
            }
            // 未能完成校验时仍阻止晋级，避免把技术故障降为可忽略的警告。
            log.warn("应用晋级目标环境预检失败", FailureDiagnostics.diagnostic(ex));
            problems.add("目标环境预检失败：" + preflightFailure(ex));
        }
        return new Preview(Objects.requireNonNullElse(target.getLiveReleaseNo(), 0), state.token(), plan.services(),
                state.dependencies().stream().map(PlatformAppDependency::getDepKey).sorted().toList(), pending, problems, warnings);
    }

    /** 分别报告已删除或换绑的依赖和待发布的连接变更，保持快照中的引用顺序。 */
    private static void checkTargetBindings(List<PlatformAppDependency> referenced,
                                            List<PlatformAppDependency> dependencies, Set<String> changedAddresses,
                                            List<String> problems, List<String> warnings) {
        Map<String, PlatformAppDependency> current = dependencies.stream()
                .collect(Collectors.toMap(PlatformAppDependency::getDepKey, d -> d));
        for (PlatformAppDependency saved : referenced) {
            PlatformAppDependency now = current.get(saved.getDepKey());
            if (now == null || !Objects.equals(now.getType(), saved.getType())
                    || !Objects.equals(now.getInstanceId(), saved.getInstanceId())) {
                problems.add("目标依赖 " + saved.getDepKey() + " 已删除或换绑，请先发布目标配置");
            }
            if (changedAddresses.contains(saved.getDepKey())) {
                warnings.add("目标依赖 " + saved.getDepKey() + " 有未发布的连接配置，本次沿用目标线上连接");
            }
        }
    }

    /** 预览收集可展示的问题，提交执行完整发布校验，两个入口共用服务告警和试渲染规则。 */
    private void checkPromotionRelease(Selection selected, State state, AppPromotionPlan plan, boolean submitting,
                                       List<String> problems, List<String> warnings) {
        PlatformApplication target = selected.target();
        // 提交校验抛出的业务异常仍由预检入口按原业务码传递。
        problems.addAll(submitting ? pipeline.validate(target, plan.next()) : pipeline.problems(target, plan.next()));
        for (String key : selected.keys()) {
            // 告警附上选中的服务键，已发现阻断项时也继续收集。
            AppServiceDesired.warnings(plan.next().services().get(key))
                    .forEach(w -> warnings.add(key + "：" + w));
        }
        if (!problems.isEmpty()) {
            return;
        }
        // 采用目标环境的下一发布号生成试渲染请求。
        AppRenderRequestDTO request = pipeline.buildRequest(target, state.maxReleaseNo() + 1, plan.next(), true);
        // 远端异常可能带有响应原文，预览和提交都只使用转换后的提示。
        AppRenderResultDTO rendered = renderForPreflight(request);
        if (rendered.getProblems() == null) {
            return;
        }
        for (AppProblemDTO problem : rendered.getProblems()) {
            ("ERROR".equals(problem.getSeverity()) ? problems : warnings).add(problem.getMessage());
        }
    }

    /** 下游返回的异常先按业务码转换，保留 401 专有类型及提交时的异常传播。 */
    private AppRenderResultDTO renderForPreflight(AppRenderRequestDTO request) {
        try {
            return client.render(request);
        } catch (K8sServerUnauthorizedException failure) {
            throw new K8sServerUnauthorizedException(failure.getCode(), preflightFailure(failure));
        } catch (CloudPlatformException failure) {
            throw new CloudPlatformException(failure.getCode(), preflightFailure(failure),
                    FailureDiagnostics.diagnostic(failure));
        }
    }

    /** 预览保留已知发布冲突和权限提示，渲染服务返回的其他异常不直接拼入问题列表。 */
    private static String preflightFailure(RuntimeException failure) {
        if (failure instanceof K8sServerUnauthorizedException) {
            return "执行面认证失败，请重新登录";
        }
        if (failure instanceof CloudPlatformException business) {
            if (Objects.equals(business.getCode(), EnumResponseType.NODE_PORT_CONFLICT.getCode())) {
                return EnumResponseType.NODE_PORT_CONFLICT.getMsg();
            }
            if (Objects.equals(business.getCode(), EnumResponseType.NON_AUTH_ENTRY_POINT.getCode())) {
                return "无权限访问目标环境";
            }
        }
        String reason = Objects.toString(failure.getMessage(), "");
        return switch (reason) {
            case "该应用已有进行中的发布，请等它结束后再发布", "渲染不可用", "无法读取线上版本清单，请刷新后重新发布",
                    "发布不含任何服务", "无权访问该命名空间", "调用 k8s-server 失败，请检查执行面服务状态" -> reason;
            default -> "请检查目标环境状态后重试";
        };
    }

    /**
     * 创建目标环境发布并返回执行 ID。
     *
     * @param request 经预览的晋级方案及用于复核的预览令牌
     * @param tenantId 租户标识
     * @param operator 发起目标环境发布的用户标识
     */
    public Long create(AppPromotionRequest request, String tenantId, String operator) {
        String auth = K8sServerGateway.currentAuthorization();
        if (auth == null || auth.isBlank()) {
            throw error("当前请求没有可用的凭据");
        }
        if (request.previewToken() == null || !request.previewToken().matches("[a-f0-9]{64}")) {
            throw error("请先预览晋级");
        }
        Selection selected = selection(request, tenantId);
        String appId = selected.target().getId();
        // 同一目标应用下，预览令牌和晋级选择共同确定去重键。重复提交直接返回已有执行 ID。
        String promotionKey = hash(List.of(request.previewToken(), selected.requestHash()));
        Long existing = releases.selectPromotionExecution(appId, promotionKey);
        if (existing != null) {
            return existing;
        }
        // 在事务外读取目标状态，先检查预览结果是否已经过期。
        State state = state(selected.target(), selected.requestHash(), false);
        // 根据这一份目标状态重建晋级计划，避免直接采用客户端的预览内容。
        AppPromotionPlan plan = plan(selected, state);
        try {
            // 先核对预览令牌，目标已变化时跳过后续集群检查。
            requireToken(request.previewToken(), state);
            // 按提交模式重新执行预检，存在阻断项时不创建发布。
            Preview preview = preflight(selected, state, plan, true);
            if (!preview.problems().isEmpty()) {
                throw error(String.join("；", preview.problems()));
            }
            // 将目标草稿更新与新发布放到同一事务，来源发布号和晋级键随发布记录保存。
            return releaseService.launch(selected.target(), auth, preview.targetLiveReleaseNo(), plan.next().toJson(),
                    "PROMOTION", request.releaseNo(), request.note(), operator, () -> {
                        // launch 已锁定目标应用。锁服务与依赖后重读版本，集群调用全部已在事务前完成。
                        PlatformApplication fresh = AppGuard.require(apps, appId, selected.target().getTenantId());
                        // 加锁重读草稿和依赖后再次核对令牌，捕获预检期间发生的修改。
                        requireToken(request.previewToken(), state(fresh, selected.requestHash(), true));
                        for (PlatformAppService patch : plan.patches()) {
                            // 逐项按版本写回目标草稿，任一冲突都中止本次晋级。
                            if (services.updateWithVersion(patch) == 0) {
                                throw error("目标服务草稿已修改，请重新预览");
                            }
                        }
                    }, new AppReleaseService.PromotionOrigin(request.appId(), promotionKey, selected.keys()));
        } catch (CloudPlatformException ex) {
            // 另一副本可能刚在预检期间提交相同的晋级。
            existing = releases.selectPromotionExecution(appId, promotionKey);
            if (existing != null) {
                return existing;
            }
            throw ex;
        }
    }

    private static void requireToken(String token, State state) {
        if (!state.token().equals(token)) {
            throw error("目标环境或晋级选择已变化，请重新预览");
        }
    }

    private static String hash(Object value) {
        try {
            byte[] json = AppSnapshot.JSON.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
