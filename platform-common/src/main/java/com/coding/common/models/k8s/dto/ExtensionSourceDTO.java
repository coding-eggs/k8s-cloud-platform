package com.coding.common.models.k8s.dto;

/**
 * 回调 Service 的来源独立于 Webhook 或 CRD 自身。只返回归属字段。
 *
 * @param releaseName Helm 发布名称
 * @param releaseNamespace Helm 发布命名空间
 * @param managedBy 资源管理方
 * @param component 关联组件
 * @param controller 控制器
 * @param controllerGroup 控制器所属组
 */
public record ExtensionSourceDTO(String releaseName, String releaseNamespace, String managedBy,
                                 String component, String controller, String controllerGroup) {}
