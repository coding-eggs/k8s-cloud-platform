package com.coding.platformapi.services;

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
            // Commit the claim before calling SMTP, which has no idempotency key.
            // SENDING after process loss denotes unknown delivery; automatic retries could duplicate it.
            if (records.claimNotice(id)!=1) {
                continue;
            }
            try {
                SnapshotRun run=records.lockRun(id);
                SnapshotPlan plan=records.lockPlan(run.getPlanId());
                // 投递时重新检查渠道。租户专属渠道必须仍归计划所属租户，未绑定租户的渠道可共用。
                NotificationChannel channel=channels.resolveEnabled(plan.getChannel());
                if (channel==null || (channel.getTenantId()!=null && !channel.getTenantId().equals(plan.getTenantId()))) {
                    throw new IllegalStateException("通知渠道已停用或归属已变更");
                }
                NotificationSender sender=senders.stream().filter(s -> s.type().equals(channel.getType())).findFirst().orElseThrow();
                List<String> recipients=users.emailsOf(users.tenantAdminUserIds(plan.getTenantId()));
                PlatformAlertEvent event=new PlatformAlertEvent();
                event.setAlertname("卷快照失败 · "+run.getSnapshotName());
                event.setSeverity("warning");
                event.setStatus("firing");
                event.setStartsAt(new Date(run.getStartedAt()));
                event.setClusterId(plan.getClusterId());
                event.setNamespace(plan.getNamespace());
                event.setId(1L);
                event.setAnnotations(json.writeValueAsString(Map.of("summary",run.getMessage(),"description","源 PVC "+plan.getPvcName())));
                sender.send(channel,recipients,List.of(event),new NotifyContext(plan.getClusterId(),
                        Map.of(1L,plan.getTenantId()),Map.of(1L,plan.getTenantId()),Map.of()));
                records.noticeResult(id,"SENT",null);
            } catch (Exception error) {
                String reason=Objects.toString(error.getMessage(),"投递失败");
                records.noticeResult(id,"FAILED",reason.substring(0,Math.min(500,reason.length())));
                log.warn("快照失败通知投递未完成，run={}",id);
            }
        }
    }
}
