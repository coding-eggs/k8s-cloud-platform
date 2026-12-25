package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.data.mapper.system.*;
import com.coding.data.models.system.*;
import com.coding.platformapi.app.*;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppPromotionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;

/** 从源环境快照生成晋级预览和执行计划，核对目标环境的依赖与发布条件。 */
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
     * @param tenantId 租户标识
     */
    public Options options(AppPromotionRequest request, String tenantId) {
        PlatformApplication source = sourceApp(request.appId(), tenantId);
        AppSnapshot snapshot = sourceSnapshot(source, request.releaseNo());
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
        List<PlatformAppService> rows = lockRows ? services.selectByAppForUpdate(appId) : services.selectByApp(appId);
        List<PlatformAppDependency> current = lockRows ? deps.selectByAppForUpdate(appId) : deps.selectByApp(appId);
        AppSnapshot live = releaseService.liveSnapshot(target);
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
     * @param tenantId 租户标识
     */
    public Preview preview(AppPromotionRequest request, String tenantId) {
        Selection selected = selection(request, tenantId);
        State state = state(selected.target(), selected.requestHash(), false);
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
        Set<String> changedAddresses = AppPending.changedDependencies(state.live().dependencies(), state.dependencies());
        List<String> pending = new ArrayList<>();
        if (!AppPending.changedFields(state.live().app(), AppSnapshot.parseMap(target.getSettingsJson())).isEmpty()) {
            pending.add(AppSettings.KEY);
        }
        AppPending.compute(state.live().services(), state.rows(), changedAddresses)
                .forEach(change -> pending.add(change.key()));
        try {
            releaseService.requireNoRunningExecution(target.getId());
            if (problems.isEmpty()) {
                List<PlatformAppDependency> referenced = AppReleasePipeline.referencedDependencies(plan.next());
                Map<String,PlatformAppDependency> current = state.dependencies().stream()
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
                AppFeatureGate.Report report = gate.release(target, state.live(), plan.next(), selected.keys());
                problems.addAll(report.problems());
                warnings.addAll(report.warnings());
                problems.addAll(dependencies.notReady(referenced));
                warnings.addAll(dependencies.degraded(referenced));
                problems.addAll(submitting ? pipeline.validate(target, plan.next()) : pipeline.problems(target, plan.next()));
                for (String key : selected.keys()) {
                    AppServiceDesired.warnings(plan.next().services().get(key))
                            .forEach(w -> warnings.add(key + "：" + w));
                }
                if (problems.isEmpty()) {
                    AppRenderResultDTO rendered =
                            client.render(pipeline.buildRequest(target, state.maxReleaseNo() + 1, plan.next(), true));
                    if (rendered.getProblems() != null) {
                        for (AppProblemDTO p : rendered.getProblems()) {
                            ("ERROR".equals(p.getSeverity()) ? problems : warnings).add(p.getMessage());
                        }
                    }
                }
            }
        } catch (RuntimeException ex) {
            if (submitting && ex instanceof CloudPlatformException denied) {
                throw denied;
            }
            problems.add("目标环境预检失败：" + ex.getMessage());
        }
        return new Preview(Objects.requireNonNullElse(target.getLiveReleaseNo(), 0), state.token(), plan.services(),
                state.dependencies().stream().map(PlatformAppDependency::getDepKey).sorted().toList(), pending, problems, warnings);
    }

    /**
     * 创建目标环境发布并返回执行 ID。
     *
     * @param tenantId 租户标识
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
        State state = state(selected.target(), selected.requestHash(), false);
        AppPromotionPlan plan = plan(selected, state);
        try {
            requireToken(request.previewToken(), state);
            Preview preview = preflight(selected, state, plan, true);
            if (!preview.problems().isEmpty()) {
                throw error(String.join("；", preview.problems()));
            }
            return releaseService.launch(selected.target(), auth, preview.targetLiveReleaseNo(), plan.next().toJson(),
                    "PROMOTION", request.releaseNo(), request.note(), operator, () -> {
                        // launch 已锁定目标应用。锁服务与依赖后重读版本，集群调用全部已在事务前完成。
                        PlatformApplication fresh = AppGuard.require(apps, appId, selected.target().getTenantId());
                        requireToken(request.previewToken(), state(fresh, selected.requestHash(), true));
                        for (PlatformAppService patch : plan.patches()) {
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
