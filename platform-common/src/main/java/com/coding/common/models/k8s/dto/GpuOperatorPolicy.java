package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Read-time and write-time decisions on the same live observation. */
public final class GpuOperatorPolicy {
    public static final String CODE = "gpu-operator";
    public static final String RELEASE = "platform-gpu-operator";

    private GpuOperatorPolicy() {}

    /** 根据容器运行时版本推断的 CDI 支持情况，无法证明节点的实际配置或设备注入结果。 */
    public enum CdiSupport {
        /** 识别为 containerd 2.4 或更高的 2.x 版本，按始终启用 CDI 处理。 */
        ALWAYS_ENABLED,
        /** 识别为 containerd 2.0 至 2.3，默认启用 CDI，本机实际配置仍需单独核实。 */
        DEFAULT_ENABLED,
        /** 识别为 containerd 1.7，按默认关闭 CDI 处理。 */
        DEFAULT_DISABLED,
        /** 识别为低于 1.7 的 containerd 1.x 版本，目标 GPU 节点的安装预检会阻止继续。 */
        UNSUPPORTED,
        /** 缺少可识别的运行时版本或版本未覆盖，无法据此判断 CDI 支持情况。 */
        UNKNOWN
    }

    private static final Pattern CONTAINERD_VERSION = Pattern.compile(
            "containerd://v?([12])[.](0|[1-9][0-9]{0,3})(?:[.](?:0|[1-9][0-9]*))?"
                    + "(?:-(?!alpha|beta|rc|pre|dev)[a-zA-Z0-9][a-zA-Z0-9.-]*)?(?:[+][a-zA-Z0-9][a-zA-Z0-9.-]*)?",
            Pattern.CASE_INSENSITIVE);

    static CdiSupport cdiSupport(String runtime) {
        Matcher version = CONTAINERD_VERSION.matcher(Objects.toString(runtime, ""));
        if (!version.matches()) {
            return CdiSupport.UNKNOWN;
        }
        int minor = Integer.parseInt(version.group(2));
        if ("1".equals(version.group(1))) {
            if (minor < 7) {
                return CdiSupport.UNSUPPORTED;
            }
            return minor == 7 ? CdiSupport.DEFAULT_DISABLED : CdiSupport.UNKNOWN;
        }
        // containerd 2.4 removed enable_cdi entirely.
        return minor >= 4 ? CdiSupport.ALWAYS_ENABLED : CdiSupport.DEFAULT_ENABLED;
    }

    /** 检查现有 GPU 组件是否符合复用条件。 */
    public static boolean reusable(GpuOperatorPreflightDTO p) {
        if (!complete(p) || p.isAllocationConflict() || !p.isDraAvailable()) {
            return false;
        }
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

    /** 检查阻止继续执行 Helm 安装的条件。 */
    public static String helmBlock(GpuOperatorPreflightDTO p) {
        if (p != null && Boolean.TRUE.equals(p.getBundledNfdPresent()) && "EXTERNAL".equals(p.getNfdOwnership())) {
            return "平台和外部 NFD 共存，请完成 NFD 迁移后再升级";
        }
        if (!complete(p)) {
            return "集群探测不完整，请检查跨命名空间读取权限和预检结果";
        }
        if (p.isAllocationConflict()) {
            return "检测到 ClusterPolicy 或已有设备分配入口。GPUCluster 不支持原地转换，请在新集群中安装。";
        }
        if (!p.isDraAvailable()) {
            return "需要 Kubernetes 1.36+ 和完整的 resource.k8s.io/v1 DRA API";
        }
        if (Boolean.FALSE.equals(p.getApiServerDraExtendedResource())) {
            return "API Server 已关闭 DRAExtendedResource，无法按规格直接申请 GPU";
        }
        if (reusable(p) || "EXTERNAL".equals(p.getOperatorOwnership()) || "EXTERNAL".equals(p.getReleaseOwnership())) {
            return "已有外部 Operator、DRA 驱动或 GPU 资源，请复用现有能力，或迁移后再安装";
        }
        if (!"ALLOWED".equals(p.getPrerequisitesAccess())) {
            return "安装权限未通过预检，请核对缺失权限";
        }
        if ("DENIED".equals(p.getPrivilegedPodCheck())) {
            return "gpu-operator 命名空间拒绝特权 Pod，请检查 Pod 安全策略和准入规则";
        }
        String policy = p.getNamespacePolicy();
        if (!"ABSENT".equals(policy) && !"PRIVILEGED".equals(policy) && !"UNLABELED".equals(policy)) {
            return "gpu-operator 命名空间的 Pod 安全策略不允许或尚未确认允许特权组件";
        }
        for (GpuOperatorPreflightDTO.NodeEvidence node : p.getNodes()) {
            if (!isGpuTarget(node)) {
                continue;
            }
            if (node.getCdiSupport() == CdiSupport.UNSUPPORTED) {
                return "GPU 节点 " + node.getName() + " 使用 " + node.getRuntime()
                        + "，该版本不支持 CDI 设备注入，请升级 containerd（推荐 2.4 或更高版本）";
            }
            if (Boolean.FALSE.equals(p.getKubeletDraExtendedResource().get(node.getName()))) {
                return "GPU 节点 " + node.getName() + " 的 kubelet 已关闭 DRAExtendedResource";
            }
            if (conflicting(node.getDriver()) || conflicting(node.getToolkit())) {
                return "GPU 节点 " + node.getName() + " 同时存在宿主机与 Operator 维护证据，请先核对节点归属";
            }
            // 通过 Linux 运行时基线的节点继续检查下一台，其他节点保留各自提示。
            if ("linux".equalsIgnoreCase(node.getOs()) && node.getRuntime() != null
                    && node.getRuntime().matches("(containerd|cri-o|crio)://.+")) {
                continue;
            }
            String runtime = Objects.toString(node.getRuntime(), "未知");
            if (runtime.startsWith("docker://")) {
                return "GPU 节点 " + node.getName()
                        + " 使用 Docker，未列入当前 Operator 运行时验证矩阵。请先迁移到适配的 containerd 或 CRI-O，或复用外部 GPU 能力";
            }
            return "GPU 节点 " + node.getName() + " 运行时为 " + runtime
                    + "，请核对 Linux、containerd 或 CRI-O 基线后重新探测";
        }
        return null;
    }


    /** 根据内核标识判断是否属于 WSL。 */
    public static boolean isWslKernel(String kernelVersion) {
        return kernelVersion != null && kernelVersion.toLowerCase(Locale.ROOT).contains("wsl");
    }

    /** 判断节点是否属于 GPU 安装目标。 */
    public static boolean isGpuTarget(GpuOperatorPreflightDTO.NodeEvidence node) {
        return Boolean.TRUE.equals(node.getWslGpuHint()) || "REPORTED".equals(node.getDiscovery())
                || "DISCOVERED".equals(node.getDiscovery())
                || ("PENDING".equals(node.getDiscovery()) && (external(node.getDriver()) || external(node.getToolkit())
                || conflicting(node.getDriver()) || conflicting(node.getToolkit())));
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
        if (reason != null) {
            return reason;
        }
        if (values == null) {
            return "缺少 GPU Operator 安装选项";
        }
        for (String key : List.of("nfd", "driver")) {
            if (!(values.get(key) instanceof Map<?, ?> group) || !(group.get("enabled") instanceof Boolean)) {
                return "安装选项必须使用布尔值：" + key + ".enabled";
            }
        }
        if (!(values.get("gpuCluster") instanceof Map<?,?> cluster) || !Boolean.TRUE.equals(cluster.get("deployCR"))
                || !(values.get("clusterPolicy") instanceof Map<?,?> policy) || !Boolean.FALSE.equals(policy.get("deployCR"))
                || !(values.get("driver") instanceof Map<?,?> driver)
                || !(driver.get("nvidiaDriverCRD") instanceof Map<?,?> cr) || !Boolean.TRUE.equals(cr.get("enabled"))
                || values.containsKey("toolkit") || values.containsKey("devicePlugin")) {
            return "仅支持 GPUCluster DRA 整卡模式";
        }
        List<GpuOperatorPreflightDTO.NodeEvidence> targets =
                p.getNodes().stream().filter(GpuOperatorPolicy::isGpuTarget).toList();
        for (GpuOperatorPreflightDTO.NodeEvidence node : targets) {
            if (!isWslKernel(node.getKernelVersion()) && !Boolean.TRUE.equals(node.getWslGpuHint())) {
                continue;
            }
            if (enabled(values, "driver") && !Boolean.TRUE.equals(node.getSkipDriver())) {
                return "WSL 节点 " + node.getName() + " 使用 Windows 驱动，请先设置 nvidia.com/gpu.deploy.driver=false";
            }
        }
        if (enabled(values, "nfd") && "EXTERNAL".equals(p.getNfdOwnership())) {
            return "已有外部 NFD，请复用并关闭 nfd.enabled";
        }
        if (!enabled(values, "nfd") && "PLATFORM".equals(p.getNfdOwnership())) {
            return "当前 NFD 随本 release 安装，请先迁移 NFD，避免升级删除正在使用的发现组件";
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
