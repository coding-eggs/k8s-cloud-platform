package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.gpu.GpuCapacity;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import java.util.*;

/**
 * Cluster-local catalog built from the same unfiltered node observation as the inventory table.
 *
 * @param nodes 节点清单
 * @param specs GPU 规格列表
 * @param classesKnown 是否已知设备类信息
 */
@Schema(description = "集群节点提供的 GPU 规格与设备类信息")
public record GpuCatalog(
        @Schema(description = "节点清单") List<NodeDTO> nodes,
        @Schema(description = "GPU 规格列表") List<Spec> specs,
        @Schema(description = "是否已知设备类信息") boolean classesKnown) {
    /**
     * 节点提供的资源键和实测显存。
     *
     * @param node 供给所在节点
     * @param resourceKey 资源键
     * @param measuredMiB 实测显存（MiB）
     */
    @Schema(description = "单个节点提供的 GPU 资源与实测显存")
    public record Supply(
            @Schema(description = "供给所在节点") String node,
            @Schema(description = "资源键") String resourceKey,
            @Schema(description = "实测显存（MiB）") Long measuredMiB) {}
    /**
     * 设备与节点、命名空间、Pod 及容器的关联。
     *
     * @param node 绑定节点
     * @param namespace 命名空间名称
     * @param pod 绑定的 Pod
     * @param container 使用设备的容器
     */
    @Schema(name = "GpuCatalogBinding", description = "GPU 设备与节点、Pod 及容器的绑定关系")
    public record Binding(
            @Schema(description = "绑定节点") String node,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "绑定的 Pod") String pod,
            @Schema(description = "使用设备的容器") String container) {}
    /**
     * 汇总同规格的供给、余量和绑定情况。
     *
     * @param id 规格标识
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     * @param supply 规格供给明细
     * @param allocatable 可分配量
     * @param remaining 剩余量
     * @param quotaMode 配额模式
     * @param deviceClass 设备类摘要
     * @param bindings 设备绑定明细
     */
    @Schema(description = "同一 GPU 规格的供给、可用余量与绑定明细")
    public record Spec(
            @Schema(description = "规格标识") String id,
            @Schema(description = "GPU 型号") String product,
            @Schema(description = "标称显存容量（GB）") Long nominalGb,
            @Schema(description = "规格供给明细") List<Supply> supply,
            @Schema(description = "可分配量") Long allocatable,
            @Schema(description = "剩余量") Long remaining,
            @Schema(description = "配额模式") String quotaMode,
            @Schema(description = "设备类摘要") GpuDeviceClass.Summary deviceClass,
            @Schema(description = "设备绑定明细") List<Binding> bindings) {}

    /** 将集群观测到的 GPU 设备整理为可供选择的资源目录。 */
    public static GpuCatalog from(List<NodeDTO> nodes) {
        return from(nodes, Map.of(), null, true);
    }

    /** 将集群观测到的 GPU 设备整理为可供选择的资源目录。 */
    static GpuCatalog from(List<NodeDTO> nodes, Map<String, GpuDeviceClass.Summary> classes,
                           Map<String, NodePodStatDTO> stats, boolean classesKnown) {
        Map<String, List<Binding>> bindings = new HashMap<>();
        // 缺少统计时下方仍返回未知绑定，只有已取得快照才区分空列表和实际绑定。
        for (NodePodStatDTO stat : stats == null ? List.<NodePodStatDTO>of() : stats.values()) {
            if (stat.getDeviceContainers() == null) {
                continue;
            }
            stat.getDeviceContainers().forEach((key, refs) -> appendBindings(stat, key, refs, bindings));
        }
        bindings.values().forEach(rows -> rows.sort(Comparator.comparing(Binding::namespace)
                .thenComparing(Binding::pod).thenComparing(Binding::container)));
        Map<String,List<NodeDTO>> groups = new TreeMap<>();
        for (NodeDTO n : nodes) {
            if (n.getGpu()==null || !GpuCapacity.supportedRuntime(n)) {
                continue;
            }
            // 只按平台 GPU 扩展资源键归组，不改变节点的供给资格。
            n.getGpu().getResources().keySet().stream()
                    .filter(key -> key.startsWith(GpuNamespaceQuota.RESOURCE_PREFIX))
                    .forEachOrdered(key -> groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(n));
        }
        List<Spec> specs = new ArrayList<>();
        groups.forEach((key,group) -> {
            String id = key.substring(key.indexOf('/')+1);
            NodeGpuDTO.Resource first = group.getFirst().getGpu().getResources().get(key);
            ArrayList<Supply> supply = new ArrayList<Supply>();
            long total = 0, free = 0;
            boolean known = true;
            for (NodeDTO node : group) {
                NodeGpuDTO.Resource r = node.getGpu().getResources().get(key);
                supply.add(new Supply(node.getName(),key,r.getMemoryMiB()));
                // 节点仍列在供给明细中。参与汇总的节点只要有一个缺少剩余量，整个规格的剩余量就标为未知。
                if (!GpuCapacity.contributes(node)) {
                    continue;
                }
                if (r.getAllocatable()!=null) {
                    total += r.getAllocatable();
                }
                if (r.getRemaining()==null) {
                    known = false;
                }
                else {
                    free += r.getRemaining();
                }
            }
            supply.sort(Comparator.comparing(Supply::node));
            specs.add(new Spec(id,first.getProduct(),first.getNominalGb(),supply,total,known ? free : null,"DRA",
                    classes.get(id), stats == null ? null : bindings.getOrDefault(key, List.of())));
        });
        // 仅管理端目录保留历史对象，不将其加入可申请的规格或计入容量。
        new TreeMap<>(classes).forEach((id, summary) -> {
            String key = GpuNamespaceQuota.RESOURCE_PREFIX + id;
            if (groups.containsKey(key) || !Set.of("NO_DEVICES", "SUPPLY_UNKNOWN", "CLASS_CONFLICT").contains(summary.state())) {
                return;
            }
            Long count = "NO_DEVICES".equals(summary.state()) ? 0L : null;
            specs.add(new Spec(id, summary.product(), summary.nominalGb(), List.of(), count, count, "UNAVAILABLE",
                    summary, stats == null ? null : bindings.getOrDefault(key, List.of())));
        });
        return new GpuCatalog(nodes, specs, classesKnown);
    }

    /** 从节点快照读取命名空间、Pod 和容器三段引用，忽略不完整的绑定。 */
    private static void appendBindings(NodePodStatDTO stat, String key, Set<String> refs,
                                       Map<String, List<Binding>> bindings) {
        for (String ref : refs) {
            String[] parts = ref.split("/", 3);
            if (parts.length == 3) {
                bindings.computeIfAbsent(key, ignored -> new ArrayList<>())
                        .add(new Binding(stat.getNodeName(), parts[0], parts[1], parts[2]));
            }
        }
    }
}
