package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 规则编辑页的通知方式候选（**窄投影**）。
 *
 * <p>刻意不带 {@code config}：SMTP 的地址/端口/发件账号是平台运维信息，
 * {@code /notification-channels/options} 是租户管理员也能调的端点。
 *
 * @param code 通知渠道编码
 * @param name 渠道名称
 * @param isDefault 是否为默认渠道
 * @param tenantId 租户标识
 */
@Schema(description = "告警规则可选的通知渠道")
public record NotificationChannelOption(
        @Schema(description = "通知渠道编码") String code,
        @Schema(description = "渠道名称") String name,
        @Schema(description = "是否为默认渠道") Boolean isDefault,
        @Schema(description = "租户标识") String tenantId) {
}
