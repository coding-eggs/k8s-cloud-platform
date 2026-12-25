package com.coding.auth.client;

/** 创建或更新客户端时只返回本次新生成的密钥。未生成任何新密钥时（包括更新内置客户端），secrets 为 null。 */
public record ClientCreated(ClientAdminView client, ClientSecrets secrets) {
}
