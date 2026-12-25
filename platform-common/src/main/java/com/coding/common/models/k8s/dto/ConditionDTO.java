package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 通用 K8s Condition（status.conditions[]）。Calico IPPool / BGP* 等 CRD 的 status 复用此结构。
 * 与 {@link NodeConditionDTO} 同形，但独立成通用类型供非 core 资源使用。
 */
@Schema(description = "Kubernetes 资源的单个状态条件")
@Data
public class ConditionDTO {
    /** 条件类型（如 Calico IPPool 的 Available / Progressing） */
    @Schema(description = "条件类型（如 Calico IPPool 的 Available / Progressing）")
    private String type;
    /** True / False / Unknown */
    @Schema(description = "状态（True / False / Unknown）")
    private String status;
    @Schema(description = "原因说明")
    private String reason;
    @Schema(description = "状态说明")
    private String message;
    @Schema(description = "最近一次状态转换时间")
    private String lastTransitionTime;
}
