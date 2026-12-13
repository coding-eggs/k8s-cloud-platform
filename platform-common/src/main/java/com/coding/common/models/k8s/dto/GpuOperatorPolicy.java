package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Read-time and write-time decisions on the same live observation. */
public final class GpuOperatorPolicy {
    public static final String CODE = "gpu-operator";
    public static final String RELEASE = "platform-gpu-operator";

    private GpuOperatorPolicy() {}

    public static boolean reusable(GpuOperatorPreflightDTO p) {
        if (!complete(p)) return false;
        return p.getControllers().stream().anyMatch(controller -> "EXTERNAL".equals(controller.getOwnership()))
                || "EXTERNAL".equals(p.getPluginState())
                || ("ABSENT".equals(p.getOperatorOwnership()) && "ABSENT".equals(p.getReleaseOwnership())
                && p.getReportedGpuNodes() > 0);
    }

    private static boolean complete(GpuOperatorPreflightDTO p) {
        return p != null && p.getUnknownScopes() != null && p.getUnknownScopes().isEmpty()
                && p.getReportedGpuNodes() != null && p.getDiscoveredGpuNodes() != null
                && known(p.getOperatorOwnership()) && known(p.getReleaseOwnership())
                && known(p.getNfdOwnership()) && known(p.getPluginState());
    }

    private static boolean known(String source) {
        return "ABSENT".equals(source) || "PLATFORM".equals(source) || "EXTERNAL".equals(source);
    }

    public static String helmBlock(GpuOperatorPreflightDTO p) {
        if (p != null && Boolean.TRUE.equals(p.getBundledNfdPresent()) && "EXTERNAL".equals(p.getNfdOwnership()))
            return "平台和外部 NFD 共存，请完成 NFD 迁移后再升级";
        if (!complete(p)) return "集群探测不完整，请检查跨命名空间读取权限和预检结果";
        if (reusable(p) || "EXTERNAL".equals(p.getOperatorOwnership()) || "EXTERNAL".equals(p.getReleaseOwnership())) {
            return "已有外部 Operator、设备插件或 GPU 资源，请复用现有能力，或迁移后再安装";
        }
        if (!"ALLOWED".equals(p.getPrerequisitesAccess())) return "安装权限未通过预检，请核对缺失权限";
        String policy = p.getNamespacePolicy();
        if (!"ABSENT".equals(policy) && !"PRIVILEGED".equals(policy) && !"UNLABELED".equals(policy)) {
            return "gpu-operator 命名空间的 Pod 安全策略不允许或尚未确认允许特权组件";
        }
        for (var node : p.getNodes()) {
            if (!target(node)) continue;
            if (conflicting(node.getDriver()) || conflicting(node.getToolkit())) {
                return "GPU 节点 " + node.getName() + " 同时存在宿主机与 Operator 维护证据，请先核对节点归属";
            }
            if (runtime(node) == ToolkitMode.HOST) {
                String runtime = Objects.toString(node.getRuntime(), "未知");
                if (runtime.startsWith("docker://")) return "GPU 节点 " + node.getName()
                        + " 使用 Docker，未列入当前 Operator 运行时验证矩阵。请先迁移到适配的 containerd 或 CRI-O，或复用外部 GPU 能力";
                return "GPU 节点 " + node.getName() + " 运行时为 " + runtime
                        + "，请核对 Linux、containerd 或 CRI-O 基线后重新探测";
            }
        }
        return null;
    }

    /** AUTO keeps the Operator defaults for future GPUs without pinning any runtime paths. */
    public enum ToolkitMode { AUTO, CONTAINERD, CRIO, HOST }

    public static boolean isWslKernel(String kernelVersion) {
        return kernelVersion != null && kernelVersion.toLowerCase(Locale.ROOT).contains("wsl");
    }

    public static ToolkitMode toolkitMode(GpuOperatorPreflightDTO p) {
        if (p == null || p.getNodes() == null || p.getNodes().isEmpty()) return ToolkitMode.HOST;
        // Before discovery finishes, stay conservative. Once a GPU is known, unrelated
        // pending nodes (e.g. a Docker control plane) do not select the GPU runtime.
        boolean gpuKnown = p.getNodes().stream().anyMatch(GpuOperatorPolicy::target);
        ToolkitMode mode = null;
        for (var node : p.getNodes()) {
            if ("ABSENT".equals(node.getDiscovery()) || Boolean.TRUE.equals(node.getSkipToolkit())
                    || (gpuKnown && !target(node))) continue;
            ToolkitMode runtime = runtime(node);
            if (runtime == ToolkitMode.HOST || (mode != null && mode != runtime)) return ToolkitMode.HOST;
            mode = runtime;
        }
        // GPU Operator v26.7.3 prefers containerd across all GPU nodes, even when
        // its Toolkit DaemonSet is excluded on the containerd node.
        if (mode == ToolkitMode.CRIO && p.getNodes().stream().anyMatch(n -> target(n)
                && Boolean.TRUE.equals(n.getSkipToolkit()) && runtime(n) == ToolkitMode.CONTAINERD))
            return ToolkitMode.HOST;
        return mode == null ? ToolkitMode.AUTO : mode;
    }

    private static ToolkitMode runtime(GpuOperatorPreflightDTO.NodeEvidence node) {
        if (!"linux".equalsIgnoreCase(node.getOs()) || node.getRuntime() == null) return ToolkitMode.HOST;
        String[] parts = node.getRuntime().split("://", 2);
        if (parts.length != 2 || parts[1].isBlank()) return ToolkitMode.HOST;
        return switch (parts[0]) {
            case "containerd" -> ToolkitMode.CONTAINERD;
            case "cri-o", "crio" -> ToolkitMode.CRIO;
            default -> ToolkitMode.HOST;
        };
    }

    private static boolean target(GpuOperatorPreflightDTO.NodeEvidence node) {
        return Boolean.TRUE.equals(node.getWslGpuHint()) || "REPORTED".equals(node.getDiscovery())
                || "DISCOVERED".equals(node.getDiscovery())
                || ("PENDING".equals(node.getDiscovery()) && (external(node.getDriver()) || external(node.getToolkit())
                || conflicting(node.getDriver()) || conflicting(node.getToolkit())));
    }

    public static boolean hostToolkitAcrossPool(GpuOperatorPreflightDTO p) {
        var candidates = p.getNodes().stream().filter(n -> !Boolean.TRUE.equals(n.getSkipToolkit()))
                .filter(n -> target(n) || "PENDING".equals(n.getDiscovery())).toList();
        return !candidates.isEmpty() && candidates.stream().allMatch(n -> external(n.getToolkit()));
    }

    private static boolean conflicting(NodeGpuDTO.Owner owner) {
        return owner != null && "CONFLICT".equals(owner.getObserved());
    }

    private static boolean external(NodeGpuDTO.Owner owner) {
        return owner != null && "EXTERNAL".equals(owner.getObserved());
    }

    /** Values are the effective, nested Helm values, after applying the previous successful settings. */
    public static String valuesBlock(GpuOperatorPreflightDTO p, Map<String, Object> values) {
        String reason = helmBlock(p);
        if (reason != null) return reason;
        if (values == null) return "缺少 GPU Operator 安装选项";
        for (String key : List.of("nfd", "driver", "toolkit")) {
            if (!(values.get(key) instanceof Map<?, ?> group) || !(group.get("enabled") instanceof Boolean))
                return "安装选项必须使用布尔值：" + key + ".enabled";
        }
        if (!(values.get("devicePlugin") instanceof Map<?, ?> plugin) || !Boolean.TRUE.equals(plugin.get("enabled"))
                || !(values.get("mig") instanceof Map<?, ?> mig) || !"none".equals(mig.get("strategy"))
                || !(values.get("migManager") instanceof Map<?, ?> manager) || !Boolean.FALSE.equals(manager.get("enabled"))) {
            return "整卡方案要求启用 Device Plugin、使用 none MIG 策略并关闭 MIG Manager";
        }
        var targets = p.getNodes().stream().filter(GpuOperatorPolicy::target).toList();
        for (var node : targets) {
            if (!isWslKernel(node.getKernelVersion()) && !Boolean.TRUE.equals(node.getWslGpuHint())) continue;
            if (enabled(values, "driver") && !Boolean.TRUE.equals(node.getSkipDriver()))
                return "WSL 节点 " + node.getName() + " 使用 Windows 驱动，请先设置 nvidia.com/gpu.deploy.driver=false";
            if (enabled(values, "toolkit") && !Boolean.TRUE.equals(node.getSkipToolkit()))
                return "WSL 节点 " + node.getName() + " 请先配置本机 Toolkit 并设置 nvidia.com/gpu.deploy.container-toolkit=false";
        }
        ToolkitMode mode = toolkitMode(p);
        if (enabled(values, "toolkit") && mode == ToolkitMode.HOST)
            return "运行时混用、尚未确认或缺少适配节点，请关闭 Toolkit 自动配置并核对宿主机环境";
        var env = ((Map<?, ?>) values.get("toolkit")).get("env");
        if (mode != ToolkitMode.CONTAINERD && env instanceof List<?> vars && vars.stream().anyMatch(
                v -> v instanceof Map<?, ?> item && item.get("name") instanceof String key && key.startsWith("CONTAINERD_")))
            return "当前节点运行时已变化，不能下发 containerd 路径，请重新探测";
        if (enabled(values, "nfd") && "EXTERNAL".equals(p.getNfdOwnership())) return "已有外部 NFD，请复用并关闭 nfd.enabled";
        if (!enabled(values, "nfd") && "PLATFORM".equals(p.getNfdOwnership()))
            return "当前 NFD 随本 release 安装，请先迁移 NFD，避免升级删除正在使用的发现组件";
        if (enabled(values, "toolkit") && targets.stream().anyMatch(n -> external(n.getToolkit())
                && !Boolean.TRUE.equals(n.getSkipToolkit()))) {
            return "目标节点已有宿主机 Toolkit。全池预装可关闭 Toolkit，混合池请先为预装节点设置 nvidia.com/gpu.deploy.container-toolkit=false";
        }
        if (enabled(values, "driver") && targets.stream().filter(n -> !external(n.getDriver())
                && !Boolean.TRUE.equals(n.getSkipDriver()))
                .map(GpuOperatorPreflightDTO.NodeEvidence::getOsImage).filter(Objects::nonNull).distinct().limit(2).count() > 1) {
            return "需要驱动容器的 GPU 节点存在不同 OS 镜像版本，请先统一基线或使用预装驱动";
        }
        return null;
    }

    private static boolean enabled(Map<String, Object> values, String group) {
        return Boolean.TRUE.equals(((Map<?, ?>) values.get(group)).get("enabled"));
    }
}
