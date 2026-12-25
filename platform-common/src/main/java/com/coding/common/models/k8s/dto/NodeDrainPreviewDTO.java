package com.coding.common.models.k8s.dto;

import java.util.List;

/** 记录节点驱逐预览的观测时间和受影响工作负载。 */
public record NodeDrainPreviewDTO(String observedAt, List<Workload> workloads) {
    /** 驱逐影响按工作负载汇总的结果。 */
    public record Workload(String namespace, String owner, Integer readyReplicas, int affectedReady,
                           String readinessNote, List<PodImpact> pods) {}
    /** 单个 Pod 的驱逐影响。 */
    public record PodImpact(String name, boolean emptyDir, String skipReason, String budget, String action) {}
}
