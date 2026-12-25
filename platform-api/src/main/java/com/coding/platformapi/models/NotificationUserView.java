package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 规则编辑页的收件人候选。email 可能为空（用户没填）
 *
 * @param id 用户标识
 * @param displayName 用户显示名称
 * @param email 通知邮箱
 */
@Schema(description = "告警规则可选的通知接收人")
public record NotificationUserView(
        @Schema(description = "用户标识") String id,
        @Schema(description = "用户显示名称") String displayName,
        @Schema(description = "通知邮箱") String email) {
}
