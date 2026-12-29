package com.coding.common.models.k8s.gpu;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 按节点设备和运行环境划分集群内的 GPU 验收组。 */
public final class GpuValidationGroups {
    private static final String ADMIN = "platform.node-restriction.kubernetes.io/gpu-";
    private static final String MATRIX = "https://docs.nvidia.com/datacenter/cloud-native/gpu-operator/";
    private static final Set<String> REQUIRED = Set.of("pool", "specId", "product", "nominalGb", "architecture",
            "gpuArchitecture", "resourceKey", "driverVersion", "toolkitVersion", "pluginVersion", "operatorVersion",
            "runtime", "runtimeBaseline", "os", "osImage", "kernel", "kubelet", "kubernetesVersion");

    private GpuValidationGroups() {}

    /**
     * 同组设备的验收信息。
     *
     * @param groupKey 验收分组键
     * @param pool 资源池
     * @param specId GPU 规格标识
     * @param product GPU 型号
     * @param architecture 设备架构
     * @param resourceKey 资源键
     * @param officialStatus 官方状态
     * @param officialSource 官方状态来源
     * @param nodes 分组内节点
     * @param representative 代表节点
     * @param selector 节点选择条件
     * @param baseline 验收基线
     * @param scope 验收范围
     * @param blockedReason 阻断验收的原因
     * @param busyNodes 本轮满足调度条件但该规格已无空闲卡的节点，不参与指纹计算和历史快照
     */
    public record Group(String groupKey, String pool, String specId, String product, String architecture,
                        String resourceKey, String officialStatus, String officialSource, List<String> nodes,
                        String representative, Map<String, String> selector, Map<String, String> baseline,
                        String scope, String blockedReason, @JsonIgnore Set<String> busyNodes) {
        /**
         * 将本轮已无空闲卡的节点保存为不可变集合。未提供该集合时，不推定任何节点缺卡。
         * 节点的忙碌状态只参与本轮选点判断，不写入验收快照。
         *
         * @param groupKey 由验收基线计算的分组指纹
         * @param pool 节点所属的 GPU 资源池
         * @param specId 本组验收的整卡规格标识
         * @param product 该规格的 GPU 型号
         * @param architecture 节点架构
         * @param resourceKey 该规格对应的设备资源键
         * @param officialStatus 当前环境的官方支持情况
         * @param officialSource 对应 GPU Operator 版本的支持矩阵地址
         * @param nodes 组内候选节点名称
         * @param representative 可调度且有空闲卡的代表节点，缺失时为空
         * @param selector 用于选择验收节点的标签条件
         * @param baseline 参与分组的设备及运行环境信息
         * @param scope 按资源池或单节点划分的验收范围
         * @param blockedReason 组内所有候选节点都受阻时的原因
         * @param busyNodes 满足调度条件但该规格已无空闲卡的节点名称
         */
        public Group {
            busyNodes = busyNodes == null ? Set.of() : Set.copyOf(busyNodes);
        }

        /** 无本轮设备用量的调用方不能推定任何节点缺卡。 */
        public Group(String groupKey, String pool, String specId, String product, String architecture,
                     String resourceKey, String officialStatus, String officialSource, List<String> nodes,
                     String representative, Map<String, String> selector, Map<String, String> baseline,
                     String scope, String blockedReason) {
            this(groupKey, pool, specId, product, architecture, resourceKey, officialStatus, officialSource,
                    nodes, representative, selector, baseline, scope, blockedReason, Set.of());
        }
    }

    /**
     * 参与验收分组的候选设备。
     *
     * @param node 候选节点
     * @param selector 节点选择条件
     * @param baseline 验收基线
     * @param scope 验收范围
     * @param blocked 阻断原因
     * @param free 是否空闲
     */
    private record Candidate(NodeDTO node, Map<String, String> selector, Map<String, String> baseline,
                             String scope, String blocked, boolean free) {}

    /**
     * 按设备特征组织 GPU 验收分组。
     *
     * @param clusterId 目标集群标识
     * @param nodes 本轮观测的节点及 GPU 资源
     * @param preflight 运行组件和节点的预检信息，缺失时沿用节点可提供的证据
     * @return 按配置指纹排序的验收组，包含可用代表节点和本轮已用满的节点
     * @throws IllegalArgumentException 集群标识为空
     */
    public static List<Group> build(String clusterId, List<NodeDTO> nodes, GpuOperatorPreflightDTO preflight) {
        if (clusterId == null || clusterId.isBlank()) {
            throw new IllegalArgumentException("缺少集群标识");
        }
        if (nodes == null) {
            return List.of();
        }
        HashMap<String, NodeEvidence> evidence = new HashMap<String, NodeEvidence>();
        if (preflight != null && preflight.getNodes() != null) {
            preflight.getNodes().forEach(e -> evidence.put(e.getName(), e));
        }
        TreeMap<String, List<Candidate>> groups = new TreeMap<String, List<Candidate>>();
        for (NodeDTO node : nodes) {
            NodeGpuDTO gpu = node.getGpu();
            if (node.getName() == null || gpu == null || !"REPORTED".equals(gpu.getDiscovery())
                    || !"WHOLE".equals(gpu.getMode()) || gpu.getResources().isEmpty()) {
                continue;
            }
            // 只按平台整卡规格分组，不能把同一节点上其他资源的余量计入当前规格。
            List<String> deviceKeys = gpu.getResources().keySet().stream()
                    .filter(key -> key.startsWith(GpuNamespaceQuota.RESOURCE_PREFIX)).toList();
            for (String key : deviceKeys) {
                Candidate candidate = candidate(clusterId, node, evidence.get(node.getName()), preflight, key);
                groups.computeIfAbsent(fingerprint(candidate.baseline()), unused -> new ArrayList<>()).add(candidate);
            }
        }
        return groups.entrySet().stream().map(e -> finish(e.getKey(), e.getValue())).toList();
    }

    /** 评估设备是否能作为验收候选并收集判定信息。 */
    private static Candidate candidate(String cluster, NodeDTO node, NodeEvidence evidence, GpuOperatorPreflightDTO preflight, String resourceKey) {
        NodeGpuDTO gpu = node.getGpu();
        Map<String, String> labels = node.getLabels() == null ? Map.<String,String>of() : node.getLabels();
        TreeMap<String, String> values = new TreeMap<String, String>();
        values.put("clusterId", cluster);
        put(values, "pool", labels.get(ADMIN + "pool"));
        NodeGpuDTO.Resource resource = gpu.getResources().get(resourceKey);
        put(values,"resourceKey",resourceKey);
        put(values,"specId",resourceKey.substring(resourceKey.indexOf('/')+1));
        put(values,"product",resource.getProduct());
        if (resource.getNominalGb()!=null) {
            put(values,"nominalGb",resource.getNominalGb().toString());
        }
        put(values, "architecture", node.getArch());
        put(values, "gpuArchitecture", labels.get("nvidia.com/gpu.family"));
        put(values, "computeMajor", labels.get("nvidia.com/gpu.compute.major"));
        put(values, "computeMinor", labels.get("nvidia.com/gpu.compute.minor"));
        put(values, "os", node.getOs());
        put(values, "osImage", node.getOsImage());
        put(values, "kernel", node.getKernelVersion());
        put(values, "kubelet", node.getKubeletVersion());
        put(values, "runtime", node.getContainerRuntimeVersion());
        put(values, "runtimeBaseline", labels.get(ADMIN + "runtime-baseline"));
        put(values, "runtimeClassName", labels.get(ADMIN + "runtime-class"));
        put(values, "operatorVersion", operatorVersion(preflight));
        put(values, "cudaRepository", cudaMirror(preflight));
        put(values, "kubernetesVersion", preflight == null ? null : preflight.getKubernetesVersion());
        // Preflight and inventory are independent reads. Do not apply observations for a different product.
        if (evidence != null && !Objects.equals(gpu.getProduct(), evidence.getProduct())) {
            evidence = null;
        }
        NodeGpuDTO.Owner observedDriver = evidence == null ? null : evidence.getDriver();
        NodeGpuDTO.Owner observedToolkit = evidence == null ? null : evidence.getToolkit();
        if (!conflicting(gpu.getDriver(), observedDriver)) {
            put(values, "driverVersion", observedVersion(gpu.getDriver(), observedDriver));
        }
        if (!conflicting(gpu.getToolkit(), observedToolkit)) {
            put(values, "toolkitVersion", observedVersion(gpu.getToolkit(), observedToolkit));
            if (!values.containsKey("toolkitVersion") && "host".equals(labels.get(ADMIN + "toolkit-owner"))) {
                put(values, "toolkitVersion", labels.get(ADMIN + "toolkit-version"));
            }
        }
        if (evidence != null) {
            put(values, "pluginVersion", evidence.getPluginVersion());
            put(values, "pluginImageId", evidence.getPluginImageId());
        }
        TreeMap<String, String> selector = new TreeMap<String,String>();
        for (String key : List.of(ADMIN + "pool", ADMIN + "runtime-baseline", ADMIN + "runtime-class",
                "nvidia.com/gpu.family", "kubernetes.io/arch")) {
            if (labels.containsKey(key)) {
                selector.put(key, labels.get(key));
            }
        }
        boolean identifiable = resource.getProduct()!=null && resource.getNominalGb()!=null;
        boolean pool = identifiable && values.keySet().containsAll(REQUIRED);
        if (!pool) {
            values.put("node", node.getName());
            put(values, "nodeCreatedAt", node.getCreationTime());
        }
        String blocked = blocked(node, identifiable, resource);
        boolean free = blocked == null && resource.getRemaining() > 0;
        return new Candidate(node, Map.copyOf(selector), values, pool ? "POOL" : "NODE", blocked, free);
    }

    private static String blocked(NodeDTO node, boolean identifiable, NodeGpuDTO.Resource resource) {
        if (!identifiable) {
            return "DRA 未提供完整的型号与显存属性";
        }
        if (!"linux".equals(node.getOs()) || node.getContainerRuntimeVersion() == null
                || !node.getContainerRuntimeVersion().matches("(containerd|cri-o|crio)://.+")) {
            return "需要 Linux 上支持 CDI 的 containerd 或 CRI-O";
        }
        if (!"amd64".equals(node.getArch()) && !"arm64".equals(node.getArch())) {
            return "节点架构缺少对应的验收镜像";
        }
        if (!"True".equals(node.getStatus()) || Boolean.TRUE.equals(node.getUnschedulable())) {
            return "节点尚未 Ready 或已禁止调度";
        }
        if (node.getTaints() != null && node.getTaints().stream().anyMatch(t ->
                ("NoSchedule".equals(t.getEffect()) || "NoExecute".equals(t.getEffect()))
                        && !"nvidia.com/gpu".equals(t.getKey()))) {
            return "节点存在验收任务无法容忍的污点";
        }
        if (resource == null || resource.getAllocatable() == null || resource.getRemaining() == null) {
            return "缺少整卡可分配量或使用量";
        }
        if (resource.getAllocatable() <= 0) {
            return "DRA 驱动尚未提供可分配的目标整卡";
        }
        return null;
    }

    private static Group finish(String key, List<Candidate> candidates) {
        candidates.sort(Comparator.comparing(c -> c.node().getName()));
        Optional<Candidate> representative = candidates.stream().filter(Candidate::free).findFirst();
        Candidate sample = representative.orElse(candidates.getFirst());
        Map<String, String> b = sample.baseline();
        String reason = candidates.stream().anyMatch(c -> c.blocked() == null) ? null : sample.blocked();
        String version = b.getOrDefault("operatorVersion", "");
        String source = null;
        if (version.matches("v?\\d+\\.\\d+\\.\\d+")) {
            String series = version.replaceFirst("^v", "").replaceFirst("\\.\\d+$", "");
            source = MATRIX + series + "/platform-support.html";
        }
        // 同组可能有多台机器，原节点可调度但无余量时才认定为选点后缺卡。
        Set<String> busyNodes = candidates.stream().filter(c -> c.blocked() == null && !c.free())
                .map(c -> c.node().getName()).collect(Collectors.toSet());
        return new Group(key, b.get("pool"), b.get("specId"), b.get("product"), b.get("architecture"), b.get("resourceKey"),
                officialStatus(b), source, candidates.stream().map(c -> c.node().getName()).toList(),
                representative.map(c -> c.node().getName()).orElse(null), sample.selector(), Map.copyOf(b), sample.scope(),
                reason, busyNodes);
    }

    /** Conservative subset verified against the repository's 26.7 matrix. Unreviewed combinations remain unknown. */
    private static String officialStatus(Map<String, String> b) {
        if (!b.getOrDefault("operatorVersion", "").matches("v?26\\.7\\.[0-9]+")) {
            return "UNKNOWN";
        }
        String product = b.getOrDefault("product", "").toUpperCase(Locale.ROOT).replace(' ', '-');
        if ("amd64".equals(b.get("architecture")) && product.contains("GEFORCE-RTX-")) {
            return "NOT_LISTED";
        }
        boolean supported = product.matches("(?:NVIDIA-)?(?:A100|H100|L4|L40S)(?:-(?:SXM[0-9]?|PCIE|[0-9]+GB))*")
                && "amd64".equals(b.get("architecture")) && "linux".equals(b.get("os"))
                && b.getOrDefault("operatorVersion", "").matches("v?26\\.7\\.3")
                && b.getOrDefault("osImage", "").matches("Ubuntu 22\\.04(?:\\.\\d+)? LTS")
                && b.getOrDefault("kernel", "").matches("5\\.15\\..*-generic")
                && b.getOrDefault("kubernetesVersion", "").matches("v?1\\.3[6-7]\\.\\d+")
                && b.getOrDefault("kubelet", "").matches("v?1\\.3[6-7]\\.\\d+")
                && b.getOrDefault("runtime", "").matches("containerd://2\\.[0-4]\\.\\d+")
                && "595.91.07".equals(b.get("driverVersion"))
                && b.getOrDefault("toolkitVersion", "").matches("v?1\\.20\\.2")
                && b.getOrDefault("pluginVersion", "").matches("v?0\\.5\\.1");
        return supported ? "SUPPORTED" : "UNKNOWN";
    }

    private static boolean conflicting(NodeGpuDTO.Owner inventory, NodeGpuDTO.Owner preflight) {
        if (inventory != null && "CONFLICT".equals(inventory.getObserved())
                || preflight != null && "CONFLICT".equals(preflight.getObserved())) {
            return true;
        }
        if (inventory == null || preflight == null) {
            return false;
        }
        if ("EXTERNAL".equals(inventory.getObserved()) && "OPERATOR".equals(preflight.getObserved())
                || "OPERATOR".equals(inventory.getObserved()) && "EXTERNAL".equals(preflight.getObserved())) {
            return true;
        }
        String a = inventory.getVersion(), b = preflight.getVersion();
        return a != null && !a.isBlank() && b != null && !b.isBlank()
                && !a.replaceFirst("^v", "").equals(b.replaceFirst("^v", ""));
    }

    private static String observedVersion(NodeGpuDTO.Owner inventory, NodeGpuDTO.Owner preflight) {
        if (preflight != null && preflight.getVersion() != null && !preflight.getVersion().isBlank()) {
            return preflight.getVersion();
        }
        return inventory == null ? null : inventory.getVersion();
    }

    // The platform mirror keeps the upstream host under the optional Harbor project.
    // Only a platform-managed release can select the mirror for an automated probe.
    static String cudaMirror(GpuOperatorPreflightDTO preflight) {
        if (preflight == null || preflight.getControllers() == null || preflight.getControllers().size() != 1) {
            return null;
        }
        GpuOperatorPreflightDTO.Controller controller = preflight.getControllers().getFirst();
        if (!"PLATFORM".equals(controller.getOwnership()) || controller.getImage() == null) {
            return null;
        }
        String image = controller.getImage().replaceFirst("(?s)@.*$", "");
        int tag = image.lastIndexOf(':');
        if (tag > image.lastIndexOf('/')) {
            image = image.substring(0, tag);
        }
        String suffix = "/nvcr.io/nvidia/gpu-operator";
        if (!image.endsWith(suffix)) {
            return null;
        }
        return image.substring(0, image.length() - suffix.length()) + "/docker.io/nvidia/cuda";
    }

    private static String operatorVersion(GpuOperatorPreflightDTO preflight) {
        if (preflight == null || preflight.getControllers() == null) {
            return null;
        }
        List<GpuOperatorPreflightDTO.Controller> controllers = preflight.getControllers();
        if (controllers.isEmpty() && "ABSENT".equals(preflight.getOperatorOwnership())) {
            return "ABSENT";
        }
        if (controllers.size() != 1 || !Boolean.TRUE.equals(controllers.getFirst().getReady())) {
            return null;
        }
        String version = controllers.getFirst().getVersion();
        return version != null && version.matches("v?[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][\\w.-]+)?") ? version : null;
    }

    private static void put(Map<String,String> map, String key, String value) {
        if (value != null && !value.isBlank() && !"UNKNOWN".equalsIgnoreCase(value)
                && !"CONFLICT".equalsIgnoreCase(value)) {
            map.put(key, value);
        }
    }

    /** Length-prefix ordered UTF-8 fields so embedded separators never alias another configuration. */
    private static String fingerprint(Map<String,String> sorted) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            sorted.forEach((key, value) -> {
                for (String field : List.of(key, value)) {
                    byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
