package com.coding.platformapi.notify;

import java.util.Set;

/** 投递记录和告警详情共用的安全提示，避免返回邮件服务或旧版投递记录中的诊断原文。 */
public final class DeliveryMessages {
    public static final String NO_RECIPIENT = "无有效收件人";
    public static final String RECIPIENT_LOOKUP = "通知收件人查询失败";
    public static final String UNSUPPORTED = "不支持的通知类型";
    public static final String SEND_FAILED = "通知发送失败，请检查通知渠道配置";
    public static final String SUPERSEDED = "告警状态已更新，已停止发送过期通知";
    public static final String CHECK_FAILED = "无法确认告警状态，已停止发送";
    public static final String INTERRUPTED = "通知发送已中断";
    public static final String CHANNEL_CHANGED = "通知渠道已不可用，已停止重试";
    public static final String UNKNOWN = "投递结果未知，请核实是否已收到通知";

    private static final Set<String> SAFE_FAILURES = Set.of(NO_RECIPIENT, RECIPIENT_LOOKUP,
            UNSUPPORTED, SEND_FAILED, SUPERSEDED, CHECK_FAILED, INTERRUPTED, CHANNEL_CHANGED, "应用重启，投递中断");

    private DeliveryMessages() {}

    /** 旧记录可能包含邮箱、SMTP 地址或响应正文。只返回平台明确提供的提示，不回传未知文本。 */
    public static String forDisplay(String status, String reason) {
        if ("UNKNOWN".equals(status)) {
            return UNKNOWN;
        }
        if (!"FAILED".equals(status)) {
            return null;
        }
        return reason != null && SAFE_FAILURES.contains(reason) ? reason : SEND_FAILED;
    }
}
