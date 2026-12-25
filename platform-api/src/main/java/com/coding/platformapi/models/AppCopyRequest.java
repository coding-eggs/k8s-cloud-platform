package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * releaseNo 为用户确认的线上版本，requestId 在同一次确认的重试之间保持不变。
 *
 * @param appId 应用标识
 * @param tenantId 租户标识
 * @param releaseNo 源应用发布版本号
 * @param targetClusterId 目标集群标识
 * @param targetNamespace 目标命名空间
 * @param name 新应用名称
 * @param requestId 复制请求标识
 */
@Schema(description = "将指定发布版本复制到目标集群和命名空间的请求")
public record AppCopyRequest(
        @Schema(description = "应用标识") String appId,
        @Schema(description = "租户标识") String tenantId,
        @Schema(description = "源应用发布版本号") Integer releaseNo,
        @Schema(description = "目标集群标识") String targetClusterId,
        @Schema(description = "目标命名空间") String targetNamespace,
        @Schema(description = "新应用名称") String name,
        @Schema(description = "复制请求标识") String requestId) {}
