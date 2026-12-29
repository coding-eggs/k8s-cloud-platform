package com.coding.platformapi.models;

import com.coding.data.models.auth.PlatformPermission;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 新建权限点及其规则刷新状态。保留权限字段与 refresh 平铺的响应格式。
 *
 * @param permission 已提交的权限记录
 * @param refresh 本地规则刷新和 Redis 通知结果
 */
@Schema(name = "Created", description = "新建的权限及规则刷新状态")
public record PermissionCreated(
        @Schema(description = "新建的权限记录") @JsonUnwrapped PlatformPermission permission,
        @Schema(description = "权限规则刷新状态") PermissionRefresh refresh) {
}
