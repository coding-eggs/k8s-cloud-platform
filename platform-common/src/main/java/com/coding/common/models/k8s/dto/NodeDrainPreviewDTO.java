package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 记录节点驱逐预览的观测时间和受影响工作负载。
 *
 * @param observedAt 驱逐影响观测时间
 * @param workloads 受影响的工作负载
 */
@Schema(description = "节点驱逐前的工作负载影响预览")
public record NodeDrainPreviewDTO(
        @Schema(description = "驱逐影响观测时间") String observedAt,
        @Schema(description = "受影响的工作负载") List<Workload> workloads) {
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
    @Schema(name = "NodeDrainPreviewWorkload", description = "单个工作负载受节点驱逐影响的副本与 Pod")
    public record Workload(
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "上级工作负载") String owner,
            @Schema(description = "已就绪副本数") Integer readyReplicas,
            @Schema(description = "受影响的就绪副本数") int affectedReady,
            @Schema(description = "就绪信息说明") String readinessNote,
            @Schema(description = "受影响的 Pod") List<PodImpact> pods) {}
    /**
     * 单个 Pod 的驱逐影响。
     *
     * @param name Pod 名称
     * @param emptyDir 是否使用 emptyDir 卷
     * @param skipReason 跳过驱逐的原因
     * @param budget 驱逐预算评估
     * @param action 建议操作
     */
    @Schema(description = "单个 Pod 的驱逐条件、预算评估与建议操作")
    public record PodImpact(
            @Schema(description = "Pod 名称") String name,
            @Schema(description = "是否使用 emptyDir 卷") boolean emptyDir,
            @Schema(description = "跳过驱逐的原因") String skipReason,
            @Schema(description = "驱逐预算评估") String budget,
            @Schema(description = "建议操作") String action) {}
}
