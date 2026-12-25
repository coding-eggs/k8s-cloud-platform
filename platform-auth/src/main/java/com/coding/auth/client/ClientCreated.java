package com.coding.auth.client;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 创建或更新客户端时只返回本次新生成的密钥。未生成任何新密钥时（包括更新内置客户端），secrets 为 null。
 *
 * @param client 新注册的客户端
 * @param secrets 生成的客户端密钥
 */
@Schema(description = "客户端注册信息及本次操作新生成的密钥")
public record ClientCreated(
        @Schema(description = "新注册的客户端") ClientAdminView client,
        @Schema(description = "生成的客户端密钥") ClientSecrets secrets) {
}
