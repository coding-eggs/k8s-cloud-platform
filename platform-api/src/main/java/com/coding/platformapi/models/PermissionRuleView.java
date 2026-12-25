package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 权限点目录中的一条规则行（行级投影）。
 *
 * <p>带 {@code id} 是为了让前端在分组视图里仍能编辑/删除具体那一行；
 * {@code description} 是行级字段，同 code 的多行各写各的。
 *
 * @param id 权限规则标识
 * @param resource 受控资源
 * @param action 允许的操作
 * @param description 规则说明
 */
@Schema(description = "权限目录中的单条资源操作规则")
public record PermissionRuleView(
        @Schema(description = "权限规则标识") String id,
        @Schema(description = "受控资源") String resource,
        @Schema(description = "允许的操作") String action,
        @Schema(description = "规则说明") String description) {
}
