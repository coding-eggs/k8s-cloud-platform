package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 绑定复制草稿中的资源。服务键、字段路径、占位值和资源类型仍匹配时，才用目标资源名替换占位值。
 *
 * @param appId 应用标识
 * @param tenantId 租户标识
 * @param serviceKey 资源引用所属的服务键
 * @param path 引用字段路径
 * @param slotId 待绑定的槽位标识
 * @param targetValue 目标资源引用值
 */
@Schema(description = "为应用复制草稿绑定目标资源的请求")
public record AppCopyBindRequest(
        @Schema(description = "应用标识") String appId,
        @Schema(description = "租户标识") String tenantId,
        @Schema(description = "资源引用所属的服务键") String serviceKey,
        @Schema(description = "引用字段路径") String path,
        @Schema(description = "待绑定的槽位标识") String slotId,
        @Schema(description = "目标资源引用值") String targetValue) {}
