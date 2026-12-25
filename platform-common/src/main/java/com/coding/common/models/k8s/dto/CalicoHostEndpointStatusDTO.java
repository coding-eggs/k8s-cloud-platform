package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Calico 实时配置。未能读取时 enabled 为空，resourceVersion 仅用于本次编辑的并发校验。
 *
 * @param enabled 主机端点功能是否启用
 * @param editable 是否允许编辑
 * @param reason 当前状态的原因
 * @param resourceVersion 资源版本号
 */
@Schema(description = "Calico 主机端点功能的启用与可编辑状态")
public record CalicoHostEndpointStatusDTO(
        @Schema(description = "主机端点功能是否启用") Boolean enabled,
        @Schema(description = "是否允许编辑") boolean editable,
        @Schema(description = "当前状态的原因") String reason,
        @Schema(description = "资源版本号") String resourceVersion) {}
