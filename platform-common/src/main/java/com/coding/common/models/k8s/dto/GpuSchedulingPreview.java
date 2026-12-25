package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

/**
 * Counts only. Node names, other tenants' Pod requests and resource identities stay server-side.
 *
 * @param observedAt 观测时间
 * @param candidates 候选节点数
 * @param matched 匹配节点数
 * @param maxFree 单个节点的最大空闲 GPU 数量，容量未知时为空
 * @param excluded 按排除原因统计的节点数
 * @param perPod 每个 Pod 的申请量
 * @param directBindingError 直接绑定检查错误
 * @param notes 调度提示
 */
@Schema(description = "按单个 Pod 估算的 GPU 调度匹配情况与排除原因")
public record GpuSchedulingPreview(
        @Schema(description = "观测时间") String observedAt,
        @Schema(description = "候选节点数") int candidates,
        @Schema(description = "匹配节点数") int matched,
        @Schema(description = "单个节点的最大空闲 GPU 数量，容量未知时为空") Long maxFree,
        @Schema(description = "按排除原因统计的节点数") Map<String,Integer> excluded,
        @Schema(description = "每个 Pod 的申请量") long perPod,
        @Schema(description = "直接绑定检查错误") String directBindingError,
        @Schema(description = "调度提示") List<String> notes) {}
