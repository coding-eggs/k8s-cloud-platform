package com.coding.platformapi.services;

import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.platformapi.notify.NotificationSender;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import static org.mockito.Mockito.*;

class SnapshotFailureNotifierTest {
    @Test void concurrentDeliveryClaimsSendOnlyOnceAndRecheckChannelOwnership() throws Exception {
        var rows=mock(SnapshotAutomationMapper.class);
        var channels=mock(NotificationChannelService.class);
        var users=mock(NotificationUserService.class);
        var sender=mock(NotificationSender.class);
        var notifier=new SnapshotFailureNotifier(rows,channels,users,List.of(sender),JsonMapper.builder().build());
        when(rows.notices()).thenReturn(List.of("r"));
        when(rows.claimNotice("r")).thenReturn(1,0,1);
        var plan=new SnapshotPlan(); plan.setId("p"); plan.setChannel("ch"); plan.setTenantId("t"); plan.setClusterId("c");
        var run=new SnapshotRun(); run.setPlanId("p"); run.setMessage("CSI unavailable"); run.setSnapshotName("backup");
        when(rows.lockRun("r")).thenReturn(run); when(rows.lockPlan("p")).thenReturn(plan);
        var channel=new NotificationChannel(); channel.setType("EMAIL");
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
