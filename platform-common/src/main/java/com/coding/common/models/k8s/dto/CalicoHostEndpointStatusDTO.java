package com.coding.common.models.k8s.dto;

/** Calico 实时配置。未能读取时 enabled 为空，resourceVersion 仅用于本次编辑的并发校验。 */
public record CalicoHostEndpointStatusDTO(Boolean enabled, boolean editable, String reason, String resourceVersion) {}
