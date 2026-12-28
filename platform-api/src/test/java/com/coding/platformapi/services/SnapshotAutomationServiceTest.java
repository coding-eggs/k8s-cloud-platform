package com.coding.platformapi.services;

import com.coding.common.security.AuthContext;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.platformapi.k8s.K8sClient;
import java.util.List;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.data.models.system.TokenUserInfo;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证快照操作对真实租户归属的核对。 */
class SnapshotAutomationServiceTest {
    /** 历史记录可能保存旧版本的异常正文，展示时过滤且不回写。 */
    @Test void historyHidesLegacyDiagnosticsIncludingNotificationErrors() {
        SnapshotRun run = new SnapshotRun();
        run.setState("FAILED");
        run.setMessage("private endpoint\n清理待重试：private cleanup failure");
        run.setNoticeState("FAILED");
        run.setNoticeError("private delivery failure");
        SnapshotAutomationService.RunView view = SnapshotAutomationService.RunView.from(run);
        assertThat(view.message()).contains("清理待重试").doesNotContain("private");
        assertThat(view.noticeError()).contains("通知").doesNotContain("private");
        assertThat(run.getMessage()).contains("private endpoint");
        assertThat(run.getNoticeError()).isEqualTo("private delivery failure");
    }

    /** 旧任务还在轮询时，未知的历史诊断不能被显示成任务已经失败。 */
    @Test void historyKeepsPendingStateWhenHidingUnknownDiagnostics() {
        SnapshotRun run = new SnapshotRun();
        run.setState("PENDING");
        run.setMessage("private scheduler diagnostic");
        assertThat(SnapshotAutomationService.RunView.from(run).message()).contains("等待")
                .doesNotContain("失败", "private");
        assertThat(run.getMessage()).isEqualTo("private scheduler diagnostic");
    }

    @Test void historyKeepsKnownResultsAndTheExitCodeOnly() {
        SnapshotRun run = new SnapshotRun();
        run.setMessage("验证容器读取失败，退出码 7 private runtime detail");
        assertThat(SnapshotAutomationService.RunView.from(run).message()).isEqualTo("验证容器读取失败，退出码 7");
        run.setMessage("验证容器已只读挂载并读取目录");
        assertThat(SnapshotAutomationService.RunView.from(run).message()).isEqualTo(run.getMessage());
        run.setMessage(null);
        assertThat(SnapshotAutomationService.RunView.from(run).message()).isNull();
    }

    final AuthContext auth=mock();
    final PlatformTenantNamespaceMapper allocations=mock();
    final SnapshotAutomationMapper rows=mock();
    final PermissionClosureService rights=mock();
    final K8sClient k8s = mock();
    final VolumeSnapshotService snapshots = mock();
    final SnapshotAutomationService service=new SnapshotAutomationService(auth,allocations,rows,k8s,snapshots,null,rights);
    final SnapshotAutomationService.Request request=new SnapshotAutomationService.Request("tenant","cluster","ns",null,null,
            null,null,null,null,"plan",false,null,null,null,null);

    @Test void suppliedTenantCannotReadAnotherTenantsHistory() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("user").build());
        when(auth.hatTenantId()).thenReturn("another");
        when(auth.isPlatformSide()).thenReturn(true);
        assertThatThrownBy(() -> service.overview(request)).hasMessageContaining("租户");
        assertThatThrownBy(() -> service.pause(request)).hasMessageContaining("租户");
        verifyNoInteractions(allocations,rows);
    }

    @Test void unscopedPlatformTokenCannotBorrowTheTargetsTenantRole() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("user").build());
        when(auth.isPlatformSide()).thenReturn(true);
        when(rights.permissions("user","tenant")).thenReturn(List.of("tenant:volumesnapshot:plan"));
        assertThatThrownBy(() -> service.pause(request)).hasMessageContaining("快照权限");
        verify(rights).permissions("user",null);
        verifyNoInteractions(allocations,rows);
    }

    @Test void resumingOnlySchedulesFutureOccurrences() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("user").build());
        when(auth.hatTenantId()).thenReturn("tenant");
        when(rights.permissions("user","tenant")).thenReturn(List.of("tenant:volumesnapshot:plan"));
        PlatformTenantNamespace allocation=new PlatformTenantNamespace(); allocation.setId("a"); allocation.setClusterId("cluster");
        when(allocations.selectByTenantClusterNs("tenant","cluster","ns")).thenReturn(allocation);
        SnapshotPlan plan=new SnapshotPlan(); plan.setId("plan"); plan.setPaused(true); plan.setZoneId("UTC"); plan.setLocalTime("12:00");
        plan.setAllocationId("different-allocation");
        when(rows.lockPlan("plan")).thenReturn(plan);
        assertThatThrownBy(() -> service.pause(request)).hasMessageContaining("计划不存在");
        plan.setAllocationId("a");
        plan.setPvcUid("uid");
        PersistentVolumeClaimDTO pvc = new PersistentVolumeClaimDTO(); pvc.setUid("uid"); pvc.setPhase("Bound");
        when(k8s.get(any(PersistentVolumeClaimDTO.class))).thenReturn(pvc);
        when(snapshots.resolveClassFor(pvc,null,"cluster")).thenThrow(new IllegalStateException("驱动未安装")).thenReturn("snap");
        assertThatThrownBy(() -> service.pause(request)).hasMessageContaining("驱动未安装");
        assertThat(plan.isPaused()).isTrue();
        verify(rows, never()).schedule(any());
        long now=System.currentTimeMillis();
        service.pause(request);
        assertThat(plan.getNextAt()).isGreaterThan(now);
        assertThat(plan.isPaused()).isFalse();
        verify(rows).schedule(plan);
    }
}
