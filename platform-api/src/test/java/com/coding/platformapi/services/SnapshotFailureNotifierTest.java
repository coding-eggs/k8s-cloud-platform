package com.coding.platformapi.services;

import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.platformapi.notify.NotificationSender;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证多执行方并发认领快照失败通知时的行为。 */
class SnapshotFailureNotifierTest {
    /** 存量任务的错误不进入通知正文，渠道异常也不写回运行记录。 */
    @Test void notificationDoesNotRelayPrivateTaskOrDeliveryDetails() throws Exception {
        SnapshotAutomationMapper rows = mock();
        NotificationChannelService channels = mock();
        NotificationUserService users = mock();
        NotificationSender sender = mock();
        SnapshotFailureNotifier notifier = new SnapshotFailureNotifier(rows, channels, users, List.of(sender),
                JsonMapper.builder().build());
        when(rows.notices()).thenReturn(List.of("r"));
        when(rows.claimNotice("r")).thenReturn(1);
        SnapshotRun run = new SnapshotRun();
        run.setPlanId("p");
        run.setSnapshotName("backup");
        run.setMessage("private driver detail");
        when(rows.lockRun("r")).thenReturn(run);
        SnapshotPlan plan = new SnapshotPlan();
        plan.setTenantId("t");
        plan.setChannel("ch");
        when(rows.lockPlan("p")).thenReturn(plan);
        NotificationChannel channel = new NotificationChannel();
        channel.setType("EMAIL");
        when(channels.resolveEnabled("ch")).thenReturn(channel);
        when(sender.type()).thenReturn("EMAIL");
        doThrow(new IllegalStateException("private delivery detail")).when(sender).send(any(), any(), any(), any());
        notifier.dispatch();
        ArgumentCaptor<List<PlatformAlertEvent>> events = ArgumentCaptor.captor();
        verify(sender).send(eq(channel), any(), events.capture(), any());
        assertThat(events.getValue().getFirst().getAnnotations()).contains("快照").doesNotContain("private");
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(rows).noticeResult(eq("r"), eq("FAILED"), reason.capture());
        assertThat(reason.getValue()).contains("通知").doesNotContain("private");
    }

    @Test void concurrentDeliveryClaimsSendOnlyOnceAndRecheckChannelOwnership() throws Exception {
        SnapshotAutomationMapper rows=mock(SnapshotAutomationMapper.class);
        NotificationChannelService channels=mock(NotificationChannelService.class);
        NotificationUserService users=mock(NotificationUserService.class);
        NotificationSender sender=mock(NotificationSender.class);
        SnapshotFailureNotifier notifier=new SnapshotFailureNotifier(rows,channels,users,List.of(sender),JsonMapper.builder().build());
        when(rows.notices()).thenReturn(List.of("r"));
        when(rows.claimNotice("r")).thenReturn(1,0,1);
        SnapshotPlan plan=new SnapshotPlan(); plan.setId("p"); plan.setChannel("ch"); plan.setTenantId("t"); plan.setClusterId("c");
        SnapshotRun run=new SnapshotRun(); run.setPlanId("p"); run.setMessage("CSI unavailable"); run.setSnapshotName("backup");
        when(rows.lockRun("r")).thenReturn(run); when(rows.lockPlan("p")).thenReturn(plan);
        NotificationChannel channel=new NotificationChannel(); channel.setType("EMAIL");
        when(channels.resolveEnabled("ch")).thenReturn(channel);
        when(sender.type()).thenReturn("EMAIL");
        when(users.tenantAdminUserIds("t")).thenReturn(List.of("admin"));
        when(users.emailsOf(List.of("admin"))).thenReturn(List.of("admin@example.test"));
        notifier.dispatch(); notifier.dispatch();
        channel.setTenantId("other");
        notifier.dispatch();
        verify(sender,times(1)).send(eq(channel),eq(List.of("admin@example.test")),any(),any());
        verify(rows).noticeResult("r","SENT",null);
        verify(rows).noticeResult(eq("r"),eq("FAILED"),contains("归属"));
    }
}
