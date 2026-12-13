package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.platformapi.components.DeepMerge;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.images.ImageSource;
import com.coding.platformapi.models.ComponentStatusDTO;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class GpuComponent {
    private GpuComponent() {}

    // 旧版 GPU 组件固定走官方。仅当快照明确选用了 Harbor 时，才在编辑或升级时沿用它。
    static ImageSource savedImageSource(Map<String, Object> platform) {
        return "PLATFORM".equals(platform.get("imageSource")) ? ImageSource.PLATFORM : ImageSource.OFFICIAL;
    }

    static void project(ComponentStatusDTO row, GpuOperatorPreflightDTO p) {
        row.setGpuPreflight(p);
        row.setGpuToolkitMode(GpuOperatorPolicy.toolkitMode(p));
        row.setGpuBlockReason(GpuOperatorPolicy.helmBlock(p));
        row.setState(ClusterComponentService.UNKNOWN);
        if (p == null) {
            row.setDetail("无法读取跨命名空间预检");
            return;
        }
        if (!p.getControllers().isEmpty()) {
            var c = p.getControllers().getFirst();
            row.setNamespace(c.getNamespace());
            row.setVersion(c.getVersion());
            row.setDesired(c.getDesiredReplicas());
            row.setReady(c.getReadyReplicas());
            if (c.getReady() != null) row.setState(Boolean.TRUE.equals(c.getReady())
                    ? ClusterComponentService.HEALTHY : ClusterComponentService.UNHEALTHY);
        } else if ("ABSENT".equals(p.getOperatorOwnership())) {
            row.setState(ClusterComponentService.NOT_INSTALLED);
        } else if ("PLATFORM".equals(p.getReleaseOwnership()) || "EXTERNAL".equals(p.getReleaseOwnership())) {
            row.setState(ClusterComponentService.UNHEALTHY);
        }
        row.setDetail(summary(p));
        if (!"PLATFORM".equals(p.getReleaseOwnership())) row.setInstalledChartVersion(null);
    }

    static String summary(GpuOperatorPreflightDTO p) {
        long ready = p.getControllers().stream().filter(c -> Boolean.TRUE.equals(c.getReady())).count();
        return "控制器 " + p.getControllers().size() + " 个，就绪 " + ready + " 个，已发现 GPU 节点 " + count(p.getDiscoveredGpuNodes())
                + "，已上报设备节点 " + count(p.getReportedGpuNodes())
                + "；已观测到 Operator 驱动就绪的节点 " + p.getNodes().stream().filter(n -> n.getDriver() != null
                        && "OPERATOR".equals(n.getDriver().getObserved())).count()
                + "，Toolkit 就绪的节点 " + p.getNodes().stream().filter(n -> n.getToolkit() != null
                        && "OPERATOR".equals(n.getToolkit().getObserved())).count()
                + "；按标签跳过驱动 " + p.getNodes().stream().filter(n -> Boolean.TRUE.equals(n.getSkipDriver())).count()
                + " 个节点，跳过 Toolkit " + p.getNodes().stream().filter(n -> Boolean.TRUE.equals(n.getSkipToolkit())).count()
                + " 个节点；独立设备插件 " + p.getPluginState() + "，NFD " + p.getNfdOwnership();
    }

    private static String count(Integer value) { return value == null ? "未知" : value.toString(); }

    static Map<String, Object> inputs(GpuOperatorPreflightDTO p, Map<String, Object> user,
                                      boolean hasBaseline) {
        Map<String, Object> values = new LinkedHashMap<>();
        var mode = GpuOperatorPolicy.toolkitMode(p);
        if (mode != GpuOperatorPolicy.ToolkitMode.CONTAINERD && user != null
                && (user.containsKey("containerdConfig") || user.containsKey("containerdSocket")))
            reject("当前节点不使用统一的 containerd 配置，请重新探测");
        if (!hasBaseline && (mode == GpuOperatorPolicy.ToolkitMode.HOST || GpuOperatorPolicy.hostToolkitAcrossPool(p)))
            values.put("toolkit.enabled", false);
        if (user != null) values.putAll(user);
        if ("EXTERNAL".equals(p.getNfdOwnership())) {
            if (Boolean.TRUE.equals(values.get("nfd.enabled"))) reject("已有外部 NFD，请选择复用现有 NFD");
            values.put("nfd.enabled", false);
        }
        return values;
    }

    /** Keep the editable paths in the operation snapshot, never forward them to an unrelated runtime. */
    static ReleaseSpec forHelm(GpuOperatorPreflightDTO p, ReleaseSpec release) {
        var values = helmValues(p, release.contractValues());
        reject(GpuOperatorPolicy.valuesBlock(p, values));
        return new ReleaseSpec(release.releaseName(), release.namespace(), release.chartCode(), release.chartVersion(),
                values, release.editableValues(), release.preserveUnknownPlaceholders(), release.primary(),
                release.appVersion(), release.applyMode());
    }

    private static Map<String, Object> helmValues(GpuOperatorPreflightDTO p, Map<String, Object> saved) {
        var values = new LinkedHashMap<>(saved);
        var configPath = values.remove("containerdConfig");
        var socketPath = values.remove("containerdSocket");
        if (GpuOperatorPolicy.toolkitMode(p) != GpuOperatorPolicy.ToolkitMode.CONTAINERD
                || !(values.get("toolkit") instanceof Map<?, ?> toolkit)
                || !Boolean.TRUE.equals(toolkit.get("enabled"))) return values;
        String config = absolutePath(configPath, "containerd 配置文件");
        String socket = absolutePath(socketPath, "containerd socket");
        if (config.equals(socket)) reject("containerd 配置文件和 socket 必须是不同路径");
        List<Map<String, String>> env = List.of(Map.of("name", "CONTAINERD_CONFIG", "value", config),
                Map.of("name", "CONTAINERD_SOCKET", "value", socket));
        return DeepMerge.merge(values, Map.of("toolkit", Map.of("env", env)));
    }

    private static String absolutePath(Object input, String label) {
        if (!(input instanceof String path) || !path.startsWith("/") || path.endsWith("/")
                || path.contains("//") || path.chars().anyMatch(Character::isISOControl)
                || List.of(path.split("/")).contains("..") || List.of(path.split("/")).contains("."))
            throw new CloudPlatformException(EnumResponseType.ERROR, label + "需要填写节点上的绝对文件路径");
        return path;
    }

    static void reject(String reason) {
        if (reason != null) throw new CloudPlatformException(EnumResponseType.ERROR, reason);
    }
}
