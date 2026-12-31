package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuSchedulingPreview;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import io.fabric8.kubernetes.api.model.*;
import java.util.*;

/** Evaluates one replica against one immutable observation of Nodes and active, bound Pods. */
public final class GpuScheduling {
    private GpuScheduling() {}

    /** 汇总调度所需的 GPU 请求量。 */
    public static Map<String,Long> requests(Pod pod) {
        return GpuPodInventory.requests(pod);
    }

    /** 计算已分配的 GPU 资源。 */
    public static Map<String,Map<String,Long>> allocated(List<Pod> pods) {
        HashMap<String, Map<String, Long>> allocated = new HashMap<String,Map<String,Long>>();
        for (Pod pod : pods) {
            String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
            if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
                continue;
            }
            String name = pod.getSpec() == null ? null : pod.getSpec().getNodeName();
            if (name == null || name.isBlank()) {
                continue;
            }
            Map<String, Long> used = allocated.computeIfAbsent(name, ignored -> new HashMap<>());
            requests(pod).forEach((key, value) -> used.merge(key,value,Math::addExact));
        }
        return allocated;
    }

    /**
     * 检查直接绑定节点与 GPU 调度约束的冲突。
     *
     * @param nodes 用于按名称查找目标节点的集群节点清单
     * @param rules 用于核实目标节点是否提供指定规格的供给规则
     * @param specId 工作负载申请的 GPU 规格标识
     * @param name Pod 直接指定的节点名称，即 {@code nodeName}
     * @return 未指定节点时返回 {@code null}，指定节点时返回禁止直接绑定的原因或调度建议
     */
    public static String directBindingError(List<NodeDTO> nodes, GpuQuotaRules rules, String specId, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        NodeDTO node = nodes.stream().filter(n -> name.equals(n.getName())).findFirst().orElse(null);
        if (node == null || node.getGpu() != null && "PENDING".equals(node.getGpu().getDiscovery())) {
            return "无法核验指定节点的 GPU 规格。请清空「节点名称」（nodeName），让调度器选择节点。";
        }
        if (node.getGpu() == null) {
            return "指定节点没有 GPU。请清空「节点名称」（nodeName），让调度器选择节点。";
        }
        if (!rules.supplies(specId,node)) {
            return "指定节点未提供所选的 GPU 规格。请清空「节点名称」（nodeName），让调度器选择节点。";
        }
        return "请清空「节点名称」（nodeName），让调度器分配 GPU。如需限定节点，请使用节点选择器或节点亲和性。";
    }

    /** 根据调度要求预览 GPU 放置结果。 */
    public static GpuSchedulingPreview preview(String observedAt, List<NodeDTO> nodes,
            Map<String,Map<String,Long>> allocated, GpuQuotaRules rules, Pod pod, String id, String key) {
        PodSpec spec = pod.getSpec();
        long amount = requests(pod).getOrDefault(key,0L);
        LinkedHashMap<String, Integer> reasons = new LinkedHashMap<String,Integer>();
        ArrayList<String> notes = new ArrayList<String>();
        NodeAffinity affinity = spec.getAffinity() == null ? null : spec.getAffinity().getNodeAffinity();
        NodeSelector required = affinity == null ? null : affinity.getRequiredDuringSchedulingIgnoredDuringExecution();
        if (affinity != null && !affinity.getPreferredDuringSchedulingIgnoredDuringExecution().isEmpty()) {
            notes.add("调度器会优先选择符合偏好（preferred）的节点，也可能选择其他节点。");
        }
        int candidates = 0;
        int matched = 0;
        Long maxFree = null;
        boolean unknownCapacity = false;
        for (NodeDTO node : nodes) {
            // 先按原优先级确定首个排除原因，再对通过节点条件的候选评估剩余量。
            String reason = exclusionReason(node, spec, required, rules, id);
            if (reason != null) {
                reasons.merge(reason, 1, Integer::sum);
                continue;
            }
            matched++;
            Long capacity = node.getGpu().getResources().get(key).getAllocatable();
            if (allocated == null || capacity == null) {
                unknownCapacity = true;
                reasons.merge("无法确认节点还有多少空闲 GPU", 1, Integer::sum);
                continue;
            }
            // 每台节点单独计算能否放下一个 Pod，不合并不同节点的空闲卡数。
            long free = Math.max(0L, capacity - allocated.getOrDefault(node.getName(), Map.of()).getOrDefault(key, 0L));
            maxFree = maxFree == null ? free : Math.max(maxFree, free);
            if (free < amount) {
                reasons.merge("单台节点的空闲 GPU 不够运行一个 Pod", 1, Integer::sum);
            } else {
                candidates++;
            }
        }
        notes.add("预览按单个 Pod 估算可用 GPU，不会预留资源。实际调度还取决于 CPU、内存、存储位置、Pod 亲和性等条件。");
        return new GpuSchedulingPreview(observedAt,candidates,matched,unknownCapacity ? null : maxFree,reasons,amount,
                directBindingError(nodes,rules,id,spec.getNodeName()),notes);
    }

    /** 每个节点只记录第一项不满足的约束，返回 null 表示可以继续检查容量。 */
    private static String exclusionReason(NodeDTO node, PodSpec spec, NodeSelector required, GpuQuotaRules rules,
                                          String id) {
        if (spec.getNodeName() != null && !spec.getNodeName().isBlank() && !spec.getNodeName().equals(node.getName())) {
            return "非指定节点";
        }
        if (!"True".equals(node.getStatus())) {
            return "节点未就绪";
        }
        if (Boolean.TRUE.equals(node.getUnschedulable())) {
            return "节点已禁止调度";
        }
        if (!rules.supplies(id, node)) {
            return "节点未上报所选 GPU 规格";
        }
        if (!node.getLabels().entrySet().containsAll(spec.getNodeSelector().entrySet())) {
            return "不符合节点选择器";
        }
        if (required != null && required.getNodeSelectorTerms().stream().noneMatch(t -> GpuQuotaRules.matches(node, t))) {
            return "不满足节点亲和性的必选条件";
        }
        if (node.getTaints() != null && node.getTaints().stream().anyMatch(t -> hard(t)
                && spec.getTolerations().stream().noneMatch(tol -> tolerates(tol, t)))) {
            return "Pod 不能容忍节点上的污点";
        }
        return null;
    }

    /** 判断节点是否符合指定放置条件。 */
    public static boolean matchesPlacement(NodeDTO n, PodSpec spec) {
        NodeAffinity affinity = spec.getAffinity() == null ? null : spec.getAffinity().getNodeAffinity();
        NodeSelector required = affinity == null ? null : affinity.getRequiredDuringSchedulingIgnoredDuringExecution();
        return n.getLabels().entrySet().containsAll(spec.getNodeSelector().entrySet())
                && (required == null || required.getNodeSelectorTerms().stream().anyMatch(t -> GpuQuotaRules.matches(n,t)));
    }

    private static boolean hard(NodeTaintDTO taint) {
        return "NoSchedule".equals(taint.getEffect()) || "NoExecute".equals(taint.getEffect());
    }

    private static boolean tolerates(Toleration tol, NodeTaintDTO taint) {
        if (tol.getEffect() != null && !tol.getEffect().isEmpty() && !tol.getEffect().equals(taint.getEffect())) {
            return false;
        }
        boolean exists = "Exists".equals(tol.getOperator());
        if (!Objects.equals(tol.getKey(),taint.getKey())) {
            return exists && (tol.getKey() == null || tol.getKey().isEmpty());
        }
        return exists || (tol.getOperator() == null || tol.getOperator().isEmpty() || "Equal".equals(tol.getOperator()))
                && Objects.toString(tol.getValue(),"").equals(Objects.toString(taint.getValue(),""));
    }
}
