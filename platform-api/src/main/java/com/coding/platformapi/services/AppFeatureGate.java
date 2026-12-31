package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.WaypointRefDTO;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.app.AppServiceFeatures;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.models.ComponentFlagDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 应用服务的组件门禁与 waypoint 校验（spec 2026-11-07 §2 / §5）。
 *
 * <ul>
 *   <li>保存：只拦「从关到开」（{@link AppServiceFeatures#newlyEnabled}），判据与报错走 {@link ComponentFeatureGuard}；</li>
 *   <li>保存应用设置（链路追踪 / 网格）：同上，见 {@link #assertSettings}；</li>
 *   <li>发布（预览 / 创建）：勾选且相对线上新开启的功能不可用 → 拦；其余生效中但组件已不可用 → 警告（不追溯）；</li>
 *   <li>回滚不调本类：回滚是止血手段，不能被门禁挡住（前端确认框自己列警告）。</li>
 * </ul>
 *
 * <p>waypoint 查询本身失败（集群断开、租户 RBAC 未覆盖 gateway group）放行并记日志，与工作负载页
 * {@code WorkloadService.requireWaypointTargetable} 同口径；查得到就必须拦。
 */
@Slf4j
@Service
public class AppFeatureGate {

    /**
     * 区分应用功能检查中的错误和警告。
     *
     * @param problems 阻断操作的问题
     * @param warnings 非阻断警告
     */
    public record Report(List<String> problems, List<String> warnings) {
    }

    private final ComponentFeatureGuard guard;
    private final ClusterComponentService components;
    private final GatewayService gateways;
    private final StorageClassService storageClasses;

    public AppFeatureGate(ComponentFeatureGuard guard, ClusterComponentService components, GatewayService gateways,
                          StorageClassService storageClasses) {
        this.guard = guard;
        this.components = components;
        this.gateways = gateways;
        this.storageClasses = storageClasses;
    }

    /**
     * 检查启用应用功能所需的前置条件。
     *
     * @param clusterId 目标集群标识
     * @param before 变更前的服务配置，作为判断功能是否新启用的基准
     * @param after 变更后的服务配置，用于检查新增功能和存储类需求
     */
    public void assertCanEnable(String clusterId, Map<String, Object> before, Map<String, Object> after) {
        if (newVolume(before, after)) {
            // 首次启用持久化或更换存储类时，检查目标集群能否使用新的存储类。
            storageClasses.requireAvailable(clusterId, storageClass(after), "开启持久化");
        }
        // 对比修改前后的配置，只检查本次新启用的功能所需组件。
        for (String code : AppServiceFeatures.newlyEnabled(before, after)) {
            guard.require(clusterId, code, "开启" + AppServiceFeatures.LABELS.getOrDefault(code, code));
        }
    }

    private static boolean persistent(Map<String, Object> data) {
        return data != null && data.get("port") != null && Boolean.TRUE.equals(data.get("persistenceEnabled"));
    }

    private static String storageClass(Map<String, Object> data) {
        return Objects.toString(data.get("storageClass"), "").trim();
    }

    private static boolean newVolume(Map<String, Object> before, Map<String, Object> after) {
        return persistent(after) && (!persistent(before) || !storageClass(before).equals(storageClass(after)));
    }

    /** waypoint 存在且能处理服务流量；name 为 null 不查 */
    public void assertWaypoint(String tenantId, String clusterId, String namespace, String name) {
        if (name == null) {
            return;
        }
        List<WaypointRefDTO> candidates;
        try {
            candidates = gateways.waypointRefs(tenantId, clusterId, namespace);
        } catch (Exception e) {
            log.warn("校验 waypoint 失败，沿用原放行策略，集群={}，命名空间={}，异常类型={}",
                    clusterId, namespace, e.getClass().getSimpleName());
            return;
        }
        String problem = waypointProblem(name, namespace, candidates);
        if (problem != null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, problem);
        }
    }

    /** 保存应用设置：只拦从关到开；waypoint 名变了才查它存在且能处理服务流量 */
    public void assertSettings(PlatformApplication app, Map<String, Object> before, Map<String, Object> after) {
        for (String code : AppSettings.newlyEnabled(before, after)) {
            guard.require(app.getClusterId(), code, "开启" + AppServiceFeatures.LABELS.getOrDefault(code, code));
        }
        if (!Objects.equals(AppSettings.waypoint(before), AppSettings.waypoint(after))) {
            // 仅在 waypoint 选择变化时按应用所属租户、集群和命名空间核验新选择。
            assertWaypoint(app.getTenantId(), app.getClusterId(), app.getNamespace(), AppSettings.waypoint(after));
        }
    }

    /**
     * 发布前门禁。逐服务看<b>生效配置</b>（服务期望 + 快照里的应用设置，{@link AppSnapshot#effective}）：
     * 勾选的服务（或勾选了应用设置时的全部服务）新开启、且组件不可用 → 拦；其余生效中但组件不可用 → 警告。
     * 同一原因涉及多个服务时合并成一条。waypoint 是应用级的，只查一次。
     */
    public Report release(PlatformApplication app, AppSnapshot live, AppSnapshot next, Collection<String> selected) {
        boolean appPicked = selected.contains(AppSettings.KEY);
        Map<String, List<String>> problems = new LinkedHashMap<>();
        Map<String, List<String>> warnings = new LinkedHashMap<>();
        Map<String, ComponentFlagDTO> flags = null;
        boolean anyService = false;
        for (String key : next.services().keySet()) {
            Map<String, Object> desired = next.effective(key);
            anyService |= desired.get("port") != null;
            // 服务或应用设置被选中时，比较生效配置判断是否新增持久化需求。
            if ((appPicked || selected.contains(key)) && newVolume(live.effective(key), desired)) {
                try {
                    // 按目标配置检查存储类，失败原因归到当前服务的发布问题。
                    storageClasses.requireAvailable(app.getClusterId(), storageClass(desired), "开启持久化");
                } catch (CloudPlatformException ex) {
                    problems.computeIfAbsent(ex.getMessage(), k -> new ArrayList<>()).add(key);
                }
            }
            Set<String> required = AppServiceFeatures.required(desired);
            if (required.isEmpty()) {
                continue;
            }
            if (flags == null) {
                flags = components.flags(app.getClusterId());
            }
            // 组件不可用时，只有本次选中且新启用的能力会产生阻断项，其他依赖只提示警告。
            boolean picked = appPicked || selected.contains(key);
            // 只有选中的变更才计算新启用的功能，未选服务的组件问题只作提示。
            Set<? extends Object> newly =
                    picked ? AppServiceFeatures.newlyEnabled(live.effective(key), desired) : Set.of();
            for (String code : required) {
                ComponentFlagDTO flag = flags.get(code);
                String reason = ComponentFeatureGuard.unavailableReason(flag);
                if (reason == null) {
                    continue;
                }
                String label = AppServiceFeatures.LABELS.getOrDefault(code, code);
                if (newly.contains(code)) {
                    problems.computeIfAbsent("无法开启" + label + "：" + reason, k -> new ArrayList<>()).add(key);
                } else {
                    warnings.computeIfAbsent(label + "依赖的组件当前不可用（" + reason + "），发布后不生效",
                            k -> new ArrayList<>()).add(key);
                }
            }
        }
        List<String> outProblems = new ArrayList<>();
        List<String> outWarnings = new ArrayList<>();
        problems.forEach((msg, keys) -> outProblems.add("服务 " + String.join("、", keys) + "：" + msg));
        warnings.forEach((msg, keys) -> outWarnings.add("服务 " + String.join("、", keys) + "：" + msg));

        String wp = AppSettings.waypoint(next.app());
        if (wp != null && anyService) {
            try {
                // 用当前租户在目标命名空间能引用的 waypoint 校验选择，是否阻断取决于是否发布应用设置。
                String problem = waypointProblem(wp, app.getNamespace(),
                        gateways.waypointRefs(app.getTenantId(), app.getClusterId(), app.getNamespace()));
                if (problem != null) {
                    (appPicked ? outProblems : outWarnings).add("应用设置：" + problem);
                }
            } catch (Exception ex) {
                log.warn("应用 {} 发布前校验 waypoint 失败，跳过本次检查，异常类型={}", app.getId(), ex.getClass().getSimpleName());
            }
        }
        return new Report(outProblems, outWarnings);
    }

    private static String waypointProblem(String name, String namespace, List<WaypointRefDTO> candidates) {
        WaypointRefDTO hit = candidates.stream().filter(r -> name.equals(r.getName())).findFirst().orElse(null);
        if (hit == null) {
            return "命名空间「" + namespace + "」下不存在 waypoint「" + name + "」"
                    + (candidates.isEmpty() ? "（该命名空间还没有 waypoint）"
                    : "，现有：" + candidates.stream().map(WaypointRefDTO::getName).collect(Collectors.joining("、")));
        }
        if (!GatewayService.canHandleService(hit.getWaypointFor())) {
            return "waypoint「" + name + "」的 " + GatewayService.WAYPOINT_FOR_LABEL + " 是「" + hit.getWaypointFor()
                    + "」，不处理发往服务的流量（istio 会静默放行、L7 不生效）；请选 service 或 all 类型的 waypoint";
        }
        return null;
    }
}
