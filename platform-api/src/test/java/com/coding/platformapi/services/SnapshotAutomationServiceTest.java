package com.coding.platformapi.services;

import com.coding.common.security.AuthContext;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.system.TokenUserInfo;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SnapshotAutomationServiceTest {
    final AuthContext auth=mock();
    final PlatformTenantNamespaceMapper allocations=mock();
    final SnapshotAutomationMapper rows=mock();
    final PermissionClosureService rights=mock();
    final SnapshotAutomationService service=new SnapshotAutomationService(auth,allocations,rows,null,null,null,rights);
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
        when(rights.permissions("user","tenant")).thenReturn(java.util.List.of("tenant:volumesnapshot:plan"));
        assertThatThrownBy(() -> service.pause(request)).hasMessageContaining("快照权限");
        verify(rights).permissions("user",null);
        verifyNoInteractions(allocations,rows);
    }

    @Test void resumingOnlySchedulesFutureOccurrences() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("user").build());
        when(auth.hatTenantId()).thenReturn("tenant");
        when(rights.permissions("user","tenant")).thenReturn(java.util.List.of("tenant:volumesnapshot:plan"));
        var allocation=new PlatformTenantNamespace(); allocation.setId("a");
        when(allocations.selectByTenantClusterNs("tenant","cluster","ns")).thenReturn(allocation);
        var plan=new SnapshotPlan(); plan.setId("plan"); plan.setPaused(true); plan.setZoneId("UTC"); plan.setLocalTime("12:00");
        plan.setAllocationId("different-allocation");
        when(rows.lockPlan("plan")).thenReturn(plan);
        assertThatThrownBy(() -> service.pause(request)).hasMessageContaining("计划不存在");
        plan.setAllocationId("a");
        long now=System.currentTimeMillis();
        service.pause(request);
        assertThat(plan.getNextAt()).isGreaterThan(now);
        assertThat(plan.isPaused()).isFalse();
        verify(rows).schedule(plan);
    }
}
