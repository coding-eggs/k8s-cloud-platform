package com.coding.common.models.k8s.dto;

/** 回调 Service 的来源独立于 Webhook 或 CRD 自身。只返回归属字段。 */
public record ExtensionSourceDTO(String releaseName, String releaseNamespace, String managedBy,
                                 String component, String controller, String controllerGroup) {}
