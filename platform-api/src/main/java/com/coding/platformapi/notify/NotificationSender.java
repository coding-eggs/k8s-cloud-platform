package com.coding.platformapi.notify;

import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.k8s.PlatformAlertEvent;

import java.util.List;

/**
 * 一种通知方式的发送实现（本轮只有 {@link EmailSender}）。
 *
 * <p>加新类型（短信 / 企微机器人 / webhook）= 新增一个实现 bean，调度处按 {@code channel.type} 选；
 * 表结构与规则侧契约都不动。
 */
public interface NotificationSender {

    /**
     * 声明发送器支持的通知渠道。
     *
     * @return 与 {@code platform_notification_channel.type} 对应的渠道类型编码
     */
    String type();

    /**
     * 发一批告警给这批收件人。
     *
     * @param channel 本次发送使用的通知渠道配置
     * @param recipients 已经过滤掉空值、去重过的地址列表（**可能是空**，此时实现应抛错而不是静默成功）
     * @param events 本批通知包含的告警事件
     * @param context    正文要用的补充信息（集群名 / 租户名 / 表达式）—— 告警 payload 里没有这些
     * @throws Exception 任何发送失败 —— 调用方按它决定重试
     */
    void send(NotificationChannel channel, List<String> recipients,
              List<PlatformAlertEvent> events, NotifyContext context) throws Exception;
}
