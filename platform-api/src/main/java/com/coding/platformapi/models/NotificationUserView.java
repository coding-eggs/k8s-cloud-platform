package com.coding.platformapi.models;

/**
 * 规则编辑页的收件人候选。email 可能为空（用户没填）
 *
 * @param id 用户标识
 * @param displayName 用户显示名称
 * @param email 通知邮箱
 */
public record NotificationUserView(String id, String displayName, String email) {
}
