package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuSchedulingPreview;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import io.fabric8.kubernetes.api.model.*;
import java.util.*;

/** Evaluates one replica against one immutable observation of Nodes and active, bound Pods. */
public final class GpuScheduling {
    private GpuScheduling() {}

    public static Map<String,Long> requests(Pod pod) {
        return GpuPodInventory.requests(pod);
    }

    public static Map<String,Map<String,Long>> allocated(List<Pod> pods) {
        var allocated = new HashMap<String,Map<String,Long>>();
        for (var pod : pods) {
            String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
            if ("Succeeded".equals(phase) || "Failed".equals(phase)) continue;
            var name = pod.getSpec() == null ? null : pod.getSpec().getNodeName();
            if (name == null || name.isBlank()) continue;
            var used = allocated.computeIfAbsent(name, ignored -> new HashMap<>());
            requests(pod).forEach((key, value) -> used.merge(key,value,Math::addExact));
        }
        return allocated;
    }

    public static String directBindingError(List<NodeDTO> nodes, GpuQuotaRules rules, String specId, String name) {
        if (name == null || name.isBlank()) return null;
        var node = nodes.stream().filter(n -> name.equals(n.getName())).findFirst().orElse(null);
        if (node == null || node.getGpu() != null && "PENDING".equals(node.getGpu().getDiscovery()))
            return "无法核验指定节点的 GPU 规格，请清除 nodeName 并使用调度器";
        if (node.getGpu() == null) return "指定节点没有 GPU，请清除 nodeName 并使用调度器";
        if (!rules.supplies(specId,node)) return "指定节点无法核实为获批整卡规格，请清除 nodeName 并使用调度器";
        return "受管 GPU 准入要求调度器绑定节点，请清除 nodeName";
    }

    public static GpuSchedulingPreview preview(String observedAt, List<NodeDTO> nodes,
            Map<String,Map<String,Long>> allocated, GpuQuotaRules rules, Pod pod, String id, String key) {
        var spec = pod.getSpec();
        long amount = requests(pod).getOrDefault(key,0L);
        var reasons = new LinkedHashMap<String,Integer>();
        var notes = new ArrayList<String>();
        var affinity = spec.getAffinity() == null ? null : spec.getAffinity().getNodeAffinity();
        var required = affinity == null ? null : affinity.getRequiredDuringSchedulingIgnoredDuringExecution();
        if (affinity != null && !affinity.getPreferredDuringSchedulingIgnoredDuringExecution().isEmpty())
            notes.add("preferred 节点亲和性仅参与排序，可能无法满足。");
        int candidates = 0;
        int matched = 0;
        Long maxFree = null;
        boolean unknownCapacity = false;
        for (var node : nodes) {
            String reason;
            if (spec.getNodeName() != null && !spec.getNodeName().isBlank() && !spec.getNodeName().equals(node.getName()))
                reason = "非指定节点";
            else if (!"True".equals(node.getStatus())) reason = "节点未就绪";
            else if (Boolean.TRUE.equals(node.getUnschedulable())) reason = "节点已禁止调度";
            else if (!rules.supplies(id,node)) reason = "未上报所选整卡规格";
            else if (!node.getLabels().entrySet().containsAll(spec.getNodeSelector().entrySet())) reason = "不符合节点选择器";
            else if (required != null && required.getNodeSelectorTerms().stream().noneMatch(t -> GpuQuotaRules.matches(node,t)))
                reason = "不符合必需节点亲和性";
            else if (node.getTaints() != null && node.getTaints().stream().anyMatch(t -> hard(t)
                    && spec.getTolerations().stream().noneMatch(tol -> tolerates(tol,t)))) reason = "存在未容忍的硬污点";
            else {
                matched++;
                Long capacity = node.getGpu().getResources().get(key).getAllocatable();
                if (allocated == null || capacity == null) {
                    unknownCapacity = true;
                    reason = "单节点余量未知";
                } else {
                    long free = Math.max(0L,capacity - allocated.getOrDefault(node.getName(),Map.of()).getOrDefault(key,0L));
                    maxFree = maxFree == null ? free : Math.max(maxFree,free);
                    if (free < amount) reason = "单节点剩余卡数不足";
                    else { candidates++; continue; }
                }
            }
            reasons.merge(reason,1,Integer::sum);
        }
        notes.add("本次仅估算每个副本的整卡放置。CPU、内存、存储拓扑、Pod 间亲和性及其他调度插件未评估；资源可能随时变化，未预留容量。");
        return new GpuSchedulingPreview(observedAt,candidates,matched,unknownCapacity ? null : maxFree,reasons,amount,
                directBindingError(nodes,rules,id,spec.getNodeName()),notes);
    }

    public static boolean matchesPlacement(NodeDTO n, PodSpec spec) {
        var affinity = spec.getAffinity() == null ? null : spec.getAffinity().getNodeAffinity();
        var required = affinity == null ? null : affinity.getRequiredDuringSchedulingIgnoredDuringExecution();
        return n.getLabels().entrySet().containsAll(spec.getNodeSelector().entrySet())
                && (required == null || required.getNodeSelectorTerms().stream().anyMatch(t -> GpuQuotaRules.matches(n,t)));
    }

    private static boolean hard(NodeTaintDTO taint) {
        return "NoSchedule".equals(taint.getEffect()) || "NoExecute".equals(taint.getEffect());
    }

    private static boolean tolerates(Toleration tol, NodeTaintDTO taint) {
        if (tol.getEffect() != null && !tol.getEffect().isEmpty() && !tol.getEffect().equals(taint.getEffect())) return false;
        boolean exists = "Exists".equals(tol.getOperator());
        if (!Objects.equals(tol.getKey(),taint.getKey()))
            return exists && (tol.getKey() == null || tol.getKey().isEmpty());
        return exists || (tol.getOperator() == null || tol.getOperator().isEmpty() || "Equal".equals(tol.getOperator()))
                && Objects.toString(tol.getValue(),"").equals(Objects.toString(taint.getValue(),""));
    }
}
