package com.coding.common.models.k8s.dto;

import java.util.List;

/**
 * 记录节点驱逐预览的观测时间和受影响工作负载。
 *
 * @param observedAt 驱逐影响观测时间
 * @param workloads 受影响的工作负载
 */
public record NodeDrainPreviewDTO(String observedAt, List<Workload> workloads) {
    /**
     * 驱逐影响按工作负载汇总的结果。
     *
     * @param namespace 命名空间名称
     * @param owner 上级工作负载
     * @param readyReplicas 已就绪副本数
     * @param affectedReady 受影响的就绪副本数
     * @param readinessNote 就绪信息说明
     * @param pods 受影响的 Pod
     */
    public record Workload(String namespace, String owner, Integer readyReplicas, int affectedReady,
                           String readinessNote, List<PodImpact> pods) {}
    /**
     * 单个 Pod 的驱逐影响。
     *
     * @param name Pod 名称
     * @param emptyDir 是否使用 emptyDir 卷
     * @param skipReason 跳过驱逐的原因
     * @param budget 驱逐预算评估
     * @param action 建议操作
     */
    public record PodImpact(String name, boolean emptyDir, String skipReason, String budget, String action) {}
}
