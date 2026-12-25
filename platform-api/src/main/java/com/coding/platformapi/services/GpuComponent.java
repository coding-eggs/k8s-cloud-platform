package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.models.ComponentStatusDTO;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在组件配置、展示摘要和 Helm 输入之间转换 GPU 安装选项。 */
final class GpuComponent {
    private GpuComponent() {}

    /** 将 GPU 组件配置投影到安装参数。 */
    static void project(ComponentStatusDTO row, GpuOperatorPreflightDTO p) {
        row.setGpuPreflight(p);
        row.setGpuBlockReason(GpuOperatorPolicy.helmBlock(p));
        row.setState(ClusterComponentService.UNKNOWN);
        if (p == null) {
            row.setDetail("无法读取跨命名空间预检");
            return;
        }
        if (!p.getControllers().isEmpty()) {
            GpuOperatorPreflightDTO.Controller c = p.getControllers().getFirst();
            row.setNamespace(c.getNamespace());
            row.setWorkloadKind("deployment");
            row.setWorkloadName(c.getName());
            row.setVersion(c.getVersion());
            row.setDesired(c.getDesiredReplicas());
            row.setReady(c.getReadyReplicas() == null ? 0 : c.getReadyReplicas());
            if (Boolean.FALSE.equals(c.getReady())) {
                if (row.getDesired() != null && row.getDesired() > 0 && row.getReady() >= row.getDesired()) {
                    row.setHealthIssues(List.of(new ComponentHealth.Issue("PENDING", "副本已就绪，控制器尚未完成更新或可用性检查。")));
                } else if (!GpuOperatorPolicy.CODE.equals(c.getNamespace()) || row.getDesired() == null) {
                    row.setHealthIssues(List.of(new ComponentHealth.Issue("UNKNOWN",
                            "控制器 " + c.getNamespace() + "/" + c.getName() + " 未就绪，请查看 GPU 预检与部署事件。")));
                }
            }
            if (c.getReady() != null) {
                row.setState(Boolean.TRUE.equals(c.getReady())
                        ? ClusterComponentService.HEALTHY : ClusterComponentService.UNHEALTHY);
            }
            if (!GpuOperatorPolicy.CODE.equals(c.getNamespace())) {
                row.setCoreServices(List.of(new ComponentHealth.Workload(c.getName(), c.getNamespace(),
                        "deployment", row.getReady(), row.getDesired(), row.getHealthIssues() == null
                        ? List.of() : row.getHealthIssues())));
            }
        } else if ("ABSENT".equals(p.getOperatorOwnership())) {
            row.setState(ClusterComponentService.NOT_INSTALLED);
        } else if ("PLATFORM".equals(p.getReleaseOwnership()) || "EXTERNAL".equals(p.getReleaseOwnership())) {
            row.setState(ClusterComponentService.UNHEALTHY);
            row.setHealthIssues(List.of(new ComponentHealth.Issue("WORKLOAD", "检测到 Helm 安装记录，但未找到 GPU Operator 控制器。")));
            row.setCoreServices(List.of(new ComponentHealth.Workload("GPU Operator", "gpu-operator",
                    "deployment", null, null, row.getHealthIssues())));
        }
        row.setDetail(summary(p));
        if (!"PLATFORM".equals(p.getReleaseOwnership())) {
            row.setInstalledChartVersion(null);
        }
    }

    static String summary(GpuOperatorPreflightDTO p) {
        long ready = p.getControllers().stream().filter(c -> Boolean.TRUE.equals(c.getReady())).count();
        return "控制器 " + p.getControllers().size() + " 个，就绪 " + ready + " 个，已发现 GPU 节点 " + count(p.getDiscoveredGpuNodes())
                + "，已上报设备节点 " + count(p.getReportedGpuNodes()) + "，在线可用节点 " + count(p.getAvailableGpuNodes())
                + "；已观测到 Operator 驱动就绪的节点 " + p.getNodes().stream().filter(n -> n.getDriver() != null
                        && "OPERATOR".equals(n.getDriver().getObserved())).count()
                + "；按标签跳过驱动 " + p.getNodes().stream().filter(n -> Boolean.TRUE.equals(n.getSkipDriver())).count()
                + " 个节点；独立 DRA 驱动 " + p.getPluginState() + "，NFD " + p.getNfdOwnership();
    }

    private static String count(Integer value) { return value == null ? "未知" : value.toString(); }

    // Helm 卸载不会清除平台操作记录。只继承可编辑开关，避免把旧分配模式的配置带入 DRA。
    static Map<String, Object> savedSwitches(Map<String, Object> previous) {
        Map<String, Object> switches = new LinkedHashMap<>();
        for (String group : List.of("driver", "nfd")) {
            if (previous.get(group) instanceof Map<?, ?> section && section.get("enabled") instanceof Boolean enabled) {
                switches.put(group, Map.of("enabled", enabled));
            }
        }
        return switches;
    }

    static Map<String, Object> inputs(GpuOperatorPreflightDTO p, Map<String, Object> user) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (user != null) {
            for (String key : user.keySet()) {
                if (!List.of("driver.enabled","nfd.enabled").contains(key)) {
                    reject("DRA 不接受安装选项 " + key);
                }
            }
            values.putAll(user);
        }
        // 检测到外部 NFD 时，即使用户没传开关，也要显式关闭此次安装中的 NFD。
        if ("EXTERNAL".equals(p.getNfdOwnership())) {
            if (Boolean.TRUE.equals(values.get("nfd.enabled"))) {
                reject("已有外部 NFD，请选择复用现有 NFD");
            }
            values.put("nfd.enabled", false);
        }
        return values;
    }

    static ReleaseSpec forHelm(GpuOperatorPreflightDTO p, ReleaseSpec release) {
        Map<String, Object> values = release.contractValues();
        reject(GpuOperatorPolicy.valuesBlock(p, values));
        return new ReleaseSpec(release.releaseName(), release.namespace(), release.chartCode(), release.chartVersion(),
                values, release.editableValues(), release.preserveUnknownPlaceholders(), release.primary(),
                release.appVersion(), release.applyMode());
    }

    static void reject(String reason) {
        if (reason != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, reason);
        }
    }
}
