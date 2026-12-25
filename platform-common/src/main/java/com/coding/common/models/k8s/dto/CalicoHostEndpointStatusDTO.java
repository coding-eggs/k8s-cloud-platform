package com.coding.common.models.k8s.dto;

/**
 * Calico 实时配置。未能读取时 enabled 为空，resourceVersion 仅用于本次编辑的并发校验。
 *
 * @param enabled 主机端点功能是否启用
 * @param editable 是否允许编辑
 * @param reason 当前状态的原因
 * @param resourceVersion 资源版本号
 */
public record CalicoHostEndpointStatusDTO(Boolean enabled, boolean editable, String reason, String resourceVersion) {}
