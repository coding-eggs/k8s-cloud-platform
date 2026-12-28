package com.coding.platformapi.services;

import com.coding.common.models.k8s.SnapshotRunMessages;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.platformapi.notify.NotificationSender;
import com.coding.platformapi.notify.NotifyContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 根据通知渠道和接收人配置分发快照失败通知。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SnapshotFailureNotifier {
    private final SnapshotAutomationMapper records;
    private final NotificationChannelService channels;
    private final NotificationUserService users;
    private final List<NotificationSender> senders;
    private final JsonMapper json;

    /** 查找快照任务对应的接收人和通知渠道并分发失败信息。 */
    @Scheduled(fixedDelayString="${platform.snapshot.notify-ms:15000}")
    public void dispatch() {
        for (String id : records.notices()) {
            // 投递前先认领任务。发送途中进程退出时，保留 SENDING 避免重复发信。
            if (records.claimNotice(id)!=1) {
                continue;
            }
            try {
                SnapshotRun run=records.lockRun(id);
                SnapshotPlan plan=records.lockPlan(run.getPlanId());
                // 渠道配置可能在提交计划后发生变化，发送前再次核对归属。
                NotificationChannel channel = requireChannel(plan);
                NotificationSender sender = senders.stream().filter(s -> s.type().equals(channel.getType()))
                        .findFirst().orElseThrow();
                // 按计划所属租户查询当前管理员的邮箱，避免沿用创建计划时的人员名单。
                List<String> recipients = users.emailsOf(users.tenantAdminUserIds(plan.getTenantId()));
                PlatformAlertEvent event=new PlatformAlertEvent();
                event.setAlertname("卷快照失败 · "+run.getSnapshotName());
                event.setSeverity("warning");
                event.setStatus("firing");
                event.setStartsAt(new Date(run.getStartedAt()));
                event.setClusterId(plan.getClusterId());
                event.setNamespace(plan.getNamespace());
                event.setId(1L);
                // 尚未投递的历史快照失败通知也要过滤驱动及集群异常详情。
                String summary = Objects.requireNonNullElse(SnapshotRunMessages.display(run.getMessage()),
                        SnapshotRunMessages.FAILED);
                event.setAnnotations(json.writeValueAsString(Map.of("summary", summary,
                        "description", "源 PVC " + plan.getPvcName())));
                sender.send(channel,recipients,List.of(event),new NotifyContext(plan.getClusterId(),
                        Map.of(1L,plan.getTenantId()),Map.of(1L,plan.getTenantId()),Map.of()));
                records.noticeResult(id,"SENT",null);
            } catch (Exception error) {
                // 发送器异常可能包含地址及收件人信息，保留投递状态和受控提示。
                String reason = SnapshotRunMessages.noticeError(error.getMessage());
                records.noticeResult(id, "FAILED", Objects.requireNonNullElse(reason, SnapshotRunMessages.DELIVERY_FAILED));
                log.warn("快照失败通知投递未完成，run={}", id, SnapshotRunMessages.forLog(error));
            }
        }
    }

    /** 租户专属渠道必须仍归计划所属租户，未绑定租户的渠道可共用。 */
    private NotificationChannel requireChannel(SnapshotPlan plan) {
        NotificationChannel channel = channels.resolveEnabled(plan.getChannel());
        if (channel == null || (channel.getTenantId() != null && !channel.getTenantId().equals(plan.getTenantId()))) {
            throw new IllegalStateException(SnapshotRunMessages.CHANNEL_UNAVAILABLE);
        }
        return channel;
    }
}
