package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;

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
@Schema(description = "Webhook 或自定义资源转换回调服务的归属信息")
public record ExtensionSourceDTO(
        @Schema(description = "Helm 发布名称") String releaseName,
        @Schema(description = "Helm 发布命名空间") String releaseNamespace,
        @Schema(description = "资源管理方") String managedBy,
        @Schema(description = "关联组件") String component,
        @Schema(description = "控制器") String controller,
        @Schema(description = "控制器所属组") String controllerGroup) {}
