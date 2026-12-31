package com.coding.platformapi.services;

import java.util.Map;
import java.util.function.Function;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.common.models.k8s.dto.ResourceQuotaUsedDTO;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;

import java.util.List;
import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

/** 验证命名空间申请中设备配额快照的保留。 */
class NamespaceRequestServiceTest {
    private final AuthContext auth = mock(AuthContext.class);
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final K8sLifecycleClient k8s = mock(K8sLifecycleClient.class);
    private final NamespaceService namespaces = mock(NamespaceService.class);
    private final NamespaceRequestService service = new NamespaceRequestService(auth, null, allocations,
            null, namespaces, k8s, null, null);

    /** 截止时间前一毫秒仍然有效，到达截止时间立即过期。 */
    @Test
    void requestExpiresAtTheExactDeadline() {
        NamespaceRequest request = new NamespaceRequest();
        long deadline = 1_800_000_000_000L;
        request.setExpiresAt(deadline);
        assertThatCode(() -> NamespaceRequestService.requireBeforeDeadline(request, deadline - 1))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> NamespaceRequestService.requireBeforeDeadline(request, deadline))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("申请截止时间已过");
    }

    @Test void gpuRequestRetainsServerSnapshotAndUsesAbsoluteTargets() {
        GpuRequestOptions view = new GpuRequestOptions("uid", 2, "EFFECTIVE", List.of(
                new GpuRequestOptions.Option("4090-24","RTX 4090",24L,"deviceclass.resource.kubernetes.io/4090-24","DRA",2L,1L,1L,4L),
                new GpuRequestOptions.Option("a100-80","A100",80L,"deviceclass.resource.kubernetes.io/a100-80","DRA",null,null,null,2L)));
        List<NamespaceRequest.GpuItem> input = List.of(new NamespaceRequest.GpuItem("4090-24",BigDecimal.valueOf(4),2L,null,null,null,null,null,null,0L),
                new NamespaceRequest.GpuItem("a100-80",BigDecimal.valueOf(2),null,null,null,null,null,null,null,0L));
        List<NamespaceRequest.GpuItem> rows = NamespaceGpuRequests.snapshot(input,view);
        assertThat(rows).extracting(NamespaceRequest.GpuItem::nominalGb).containsExactly(24L,80L);
        assertThat(rows.getFirst().used()).isEqualTo(1L);
        assertThatThrownBy(() -> NamespaceGpuRequests.snapshot(List.of(input.getFirst(),input.getFirst()),view)).hasMessageContaining("重复");
        NamespaceRequest.GpuItem fractional =
                new NamespaceRequest.GpuItem("4090-24",new BigDecimal("2.5"),2L,null,null,null,null,null,null,0L);
        assertThatThrownBy(() -> NamespaceGpuRequests.snapshot(List.of(fractional),view)).hasMessageContaining("整数");
    }

    @Test void approvedFirstGpuRequestWritesNativeLimits() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        NamespaceGpuRequests gpu = new NamespaceGpuRequests(client);
        NamespaceRequest request =
                new NamespaceRequest(); request.setClusterId("c"); request.setNamespace("ns"); request.setKind("OPEN");
        GpuRequestOptions.Option spec = new GpuRequestOptions.Option("rtx","RTX 4090",24L,
                "deviceclass.resource.kubernetes.io/rtx","DRA",null,null,null,2L);
        GpuRequestOptions initial = new GpuRequestOptions(null,0,"NEW",List.of(spec));
        request.setGpuItems(NamespaceGpuRequests.snapshot(List.of(new NamespaceRequest.GpuItem("rtx",
                BigDecimal.TWO,null,null,null,null,null,null,null,null)), initial));
        when(client.gpuOptions(any())).thenReturn(new GpuRequestOptions(
                "new-uid",0,"UNMANAGED",List.of(spec)));
        when(client.applyGpuQuotas(any())).thenReturn(new GpuNamespaceQuota.View(
                "new-uid",1,"EFFECTIVE",null,List.of(new GpuNamespaceQuota.Row(
                        "rtx","deviceclass.resource.kubernetes.io/rtx","DRA",2L,0L,2L))));
        gpu.apply(request,"new-uid");
        InOrder calls = inOrder(client);
        calls.verify(client).applyGpuQuotas(argThat(change -> change.limits().get("rtx").equals(BigDecimal.TWO)));
    }

    @Test void newApprovalCopiesOnlyRequestedValuesForBothQuotaFormats() {
        NamespaceRequest multi = new NamespaceRequest();
        multi.setQuotaItems(List.of(new NamespaceRequest.QuotaItem("pods", null, BigDecimal.TEN, BigDecimal.ONE)));
        NamespaceRequestService.approveQuotaItems(multi);
        assertThat(multi.getQuotaItems().getFirst().approvedValue()).isEqualTo(BigDecimal.TEN);
        NamespaceRequest legacy = new NamespaceRequest();
        legacy.setQuotaKey("pods");
        legacy.setTargetValue(BigDecimal.TEN);
        legacy.setApprovedValue(BigDecimal.ONE);
        NamespaceRequestService.approveQuotaItems(legacy);
        assertThat(legacy.getApprovedValue()).isEqualTo(BigDecimal.TEN);
    }

    @Test void appliesMultipleApprovedLimitsInOneQuotaUpdate() {
        NamespaceRequest request = new NamespaceRequest();
        request.setClusterId("cluster");
        request.setNamespace("demo");
        request.setQuotaItems(List.of(
                new NamespaceRequest.QuotaItem("pods", BigDecimal.TEN, BigDecimal.valueOf(30), BigDecimal.valueOf(20)),
                new NamespaceRequest.QuotaItem("requestsCpu", BigDecimal.ONE, BigDecimal.valueOf(3), BigDecimal.valueOf(2))));
        ResourceQuotaDTO live = new ResourceQuotaDTO();
        live.setPods(10);
        live.setRequestsCpu(BigDecimal.ONE);
        live.setPersistentVolumeClaims(4);
        when(namespaces.quotaGet("cluster", "demo")).thenReturn(live);
        service.applyQuota(request);
        verify(namespaces).quotaUpsert(argThat(update -> update.getQuota().getPods() == 20
                && BigDecimal.valueOf(2).equals(update.getQuota().getRequestsCpu())
                && update.getQuota().getPersistentVolumeClaims() == 4));
        service.applyQuota(request);
        verify(namespaces, times(1)).quotaUpsert(any());
    }

    @Test void mixedRequestWaitsForObservedCpuQuotaEvenIfDesiredObjectAlreadyMatches() {
        NamespaceRequest r = new NamespaceRequest();
        r.setGpuItems(List.of(new NamespaceRequest.GpuItem("4090",BigDecimal.ONE,null,null,null,null,null,null,null,null)));
        r.setClusterId("cluster"); r.setNamespace("demo");
        r.setQuotaItems(List.of(new NamespaceRequest.QuotaItem("pods",null,BigDecimal.TEN,BigDecimal.TEN)));
        ResourceQuotaDTO q = new ResourceQuotaDTO(); q.setPods(10);
        when(namespaces.quotaGet("cluster","demo")).thenReturn(q);
        assertThatThrownBy(() -> service.applyQuota(r)).isInstanceOf(NamespaceGpuRequests.AwaitingConfirmation.class);
        ResourceQuotaUsedDTO observed = new ResourceQuotaUsedDTO();
        observed.setPods(10); q.setObservedHard(observed);
        service.applyQuota(r);
        verify(namespaces,never()).quotaUpsert(any());
    }

    @Test void staleLimitPreventsWritingAnyOfTheRequestedItems() {
        NamespaceRequest request = new NamespaceRequest();
        request.setClusterId("cluster");
        request.setNamespace("demo");
        request.setQuotaItems(List.of(
                new NamespaceRequest.QuotaItem("pods", BigDecimal.TEN, BigDecimal.valueOf(30), BigDecimal.valueOf(20)),
                new NamespaceRequest.QuotaItem("requestsCpu", BigDecimal.ONE, BigDecimal.valueOf(4), BigDecimal.valueOf(3))));
        ResourceQuotaDTO live = new ResourceQuotaDTO();
        live.setPods(10);
        live.setRequestsCpu(BigDecimal.TWO);
        when(namespaces.quotaGet("cluster", "demo")).thenReturn(live);
        assertThatThrownBy(() -> service.applyQuota(request)).hasMessageContaining("requestsCpu");
        assertThat(live.getPods()).isEqualTo(10);
        verify(namespaces, never()).quotaUpsert(any());
    }

    @Test void legacySingleItemUsesTheSameQuotaUpdate() {
        NamespaceRequest request = new NamespaceRequest();
        request.setClusterId("cluster");
        request.setNamespace("demo");
        request.setQuotaKey("persistentVolumeClaims");
        request.setBaseline(BigDecimal.valueOf(4));
        request.setTargetValue(BigDecimal.TEN);
        request.setApprovedValue(BigDecimal.valueOf(6));
        ResourceQuotaDTO live = new ResourceQuotaDTO();
        live.setPersistentVolumeClaims(4);
        when(namespaces.quotaGet("cluster", "demo")).thenReturn(live);
        service.applyQuota(request);
        verify(namespaces).quotaUpsert(argThat(update -> update.getQuota().getPersistentVolumeClaims() == 6));
    }

    private void expiredSpace() {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("allocation");
        row.setClusterId("cluster");
        row.setNamespace("demo");
        row.setLifecycle("EXPIRED");
        row.setExpiresAt(1L);
        row.setNamespaceUid("original");
        when(auth.isPlatformSide()).thenReturn(true);
        when(allocations.lock("allocation")).thenReturn(row);
        when(allocations.selectByPrimaryKey("allocation")).thenReturn(row);
        when(allocations.selectByClusterAndNs("cluster", "demo")).thenReturn(List.of(row));
        when(k8s.recoveryPreview("cluster", "demo")).thenReturn(new NamespaceRecoveryPreview("original", 3, List.of(), List.of()));
    }

    @Test void resourceRecoveryRequiresTheOriginalUid() {
        expiredSpace();
        assertThatThrownBy(() -> service.reclaim(new NamespaceRequestService.Recovery("allocation","replacement","","EXPIRED",1L),false))
                .isInstanceOf(IllegalArgumentException.class);
        verify(allocations, never()).transition(anyString(), anyString(), any());
        service.reclaim(new NamespaceRequestService.Recovery("allocation","original","","EXPIRED",1L),false);
        verify(allocations).transition("allocation","STOPPING",null);
    }

    @Test void missingUidCannotBeClaimedByStoppingOrDeleting() {
        expiredSpace();
        allocations.lock("allocation").setNamespaceUid(null);
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation","original","demo","EXPIRED",1L);
        for (boolean delete : List.of(true,false)) {
            assertThatThrownBy(() -> service.reclaim(request,delete)).hasMessageContaining("缺少空间 UID");
        }
        verify(allocations,never()).bindUid(anyString(),anyString(),ArgumentMatchers.anyLong());
        verify(allocations,never()).transition(anyString(),anyString(),any());
    }

    @Test void crossNamespaceDependenciesBlockDeletionEvenAfterPreview() {
        expiredSpace();
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation","original","demo","EXPIRED",1L);
        service.preview(request);
        when(allocations.impact(any())).thenReturn(List.of(new PlatformTenantNamespaceMapper.Impact("BLOCK","other/api")));
        assertThatThrownBy(() -> service.reclaim(request,true)).hasMessageContaining("other/api");
        verify(allocations,never()).transition(anyString(),anyString(),any());
    }

    @Test void onlyStoppedUnexpiredAllocationsCanBeRestored() {
        expiredSpace();
        PlatformTenantNamespace row = allocations.lock("allocation");
        row.setLifecycle("STOPPED");
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation","original","","STOPPED",null);
        assertThatThrownBy(() -> service.restore(request)).hasMessageContaining("有效期");
        row.setExpiresAt(null);
        assertThatThrownBy(() -> service.reclaim(request,true)).hasMessageContaining("确认");
        service.restore(request);
        verify(allocations).transition("allocation","RESTORING",null);
    }

    @Test void protectedAndSharedNamespacesCannotEnterDeletionEvenWithCorrectName() {
        expiredSpace();
        PlatformTenantNamespace row = allocations.lock("allocation");
        row.setLifecycle("ACTIVE");
        row.setExpiresAt(null);
        for (String name : List.of("default", "platform-system")) {
            row.setNamespace(name);
            NamespaceRequestService.Recovery request =
                    new NamespaceRequestService.Recovery("allocation", "original", name, "ACTIVE", null);
            assertThatThrownBy(() -> service.reclaim(request, true)).hasMessageContaining("受保护");
        }
        row.setNamespace("demo");
        PlatformTenantNamespace other = new PlatformTenantNamespace();
        other.setId("another-allocation");
        when(allocations.selectByClusterAndNs("cluster", "demo")).thenReturn(List.of(row, other));
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation", "original", "demo", "ACTIVE", null);
        assertThatThrownBy(() -> service.reclaim(request, true)).hasMessageContaining("其他分配");
        verify(k8s, never()).recoveryPreview(anyString(), anyString());
        verify(allocations, never()).transition(anyString(), anyString(), any());
    }

    @Test void confirmedDeletionWorksWithoutExpiryOrPriorStop() {
        expiredSpace();
        PlatformTenantNamespace row = allocations.lock("allocation");
        row.setLifecycle("ACTIVE");
        row.setExpiresAt(null);
        service.reclaim(new NamespaceRequestService.Recovery("allocation","original","demo","ACTIVE",null), true);
        verify(allocations).transition("allocation","DELETING",null);
        verify(allocations, never()).deleteByPrimaryKey(anyString());
    }

    @Test void unexpiredSpaceRequiresFreshConfirmationFromPlatformView() {
        expiredSpace();
        PlatformTenantNamespace row = allocations.lock("allocation");
        long until = System.currentTimeMillis() + 86_400_000;
        row.setLifecycle("ACTIVE");
        row.setExpiresAt(until);
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation","original","demo","ACTIVE",until);
        assertThatThrownBy(() -> service.reclaim(new NamespaceRequestService.Recovery(
                "allocation","original","demo","EXPIRED",1L), true)).hasMessageContaining("有效期");
        assertThatThrownBy(() -> service.reclaim(new NamespaceRequestService.Recovery(
                "allocation","original","demo","ACTIVE",until - 1), true)).hasMessageContaining("有效期");
        assertThatThrownBy(() -> service.reclaim(new NamespaceRequestService.Recovery(
                "allocation","original","","ACTIVE",until), true)).hasMessageContaining("确认");
        assertThatThrownBy(() -> service.reclaim(new NamespaceRequestService.Recovery(
                "allocation","replacement","demo","ACTIVE",until), true)).hasMessageContaining("确认");
        when(auth.hatTenantId()).thenReturn("tenant");
        assertThatThrownBy(() -> service.reclaim(request,true)).hasMessageContaining("平台视图");
        when(auth.hatTenantId()).thenReturn(null);
        verify(allocations, never()).transition(anyString(), anyString(), any());
        service.reclaim(request,true);
        verify(allocations).transition("allocation","DELETING",null);
    }

    @Test void stoppedUnexpiredSpaceCanBeDeletedButRecoveryInProgressCannot() {
        expiredSpace();
        PlatformTenantNamespace row = allocations.lock("allocation");
        row.setExpiresAt(null);
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation","original","demo","STOPPED",null);
        for (String state : List.of("RESTORING", "STOPPING", "DELETING")) {
            row.setLifecycle(state);
            assertThatThrownBy(() -> service.reclaim(request,true)).hasMessageContaining("正在处理");
        }
        row.setLifecycle("STOPPED");
        service.reclaim(request,true);
        verify(allocations).transition("allocation","DELETING",null);
    }

    @Test void deletionRequiresBothThePlatformIdentityAndTheExactSpaceName() {
        expiredSpace();
        NamespaceRequestService.Recovery request =
                new NamespaceRequestService.Recovery("allocation","original","demo","EXPIRED",1L);
        when(auth.isPlatformSide()).thenReturn(false);
        assertThatThrownBy(() -> service.reclaim(request,true)).isInstanceOf(IllegalArgumentException.class);
        when(auth.isPlatformSide()).thenReturn(true);
        assertThatThrownBy(() -> service.reclaim(new NamespaceRequestService.Recovery("allocation","original","other","EXPIRED",1L),true))
                .isInstanceOf(IllegalArgumentException.class);
        verify(allocations, never()).transition(anyString(), anyString(), any());
        service.reclaim(request,true);
        verify(allocations).transition("allocation","DELETING",null);
    }

    @Test void validatesAbsoluteGpuTargetAtSubmissionApprovalAndExecution() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        NamespaceGpuRequests gpu = new NamespaceGpuRequests(client);
        NamespaceRequest.GpuItem item =
                new NamespaceRequest.GpuItem("rtx", BigDecimal.valueOf(3), 2L, null,null,null,null,null,null,0L);
        Function<Long,GpuRequestOptions> supply = total -> new GpuRequestOptions("uid",1,"EFFECTIVE",
                List.of(new GpuRequestOptions.Option("rtx","RTX",24L,"deviceclass.resource.kubernetes.io/rtx",
                        "DRA",2L,2L,0L,total)));
        List<NamespaceRequest.GpuItem> input = List.of(item);
        assertThatThrownBy(() -> NamespaceGpuRequests.snapshot(input,supply.apply(2L))).hasMessageContaining("总量 2 张");
        assertThatThrownBy(() -> NamespaceGpuRequests.snapshot(input,supply.apply(null))).hasMessageContaining("无法确认");
        List<NamespaceRequest.GpuItem> submitted = NamespaceGpuRequests.snapshot(input,supply.apply(3L));
        assertThatThrownBy(() -> NamespaceGpuRequests.confirm(submitted,supply.apply(1L))).hasMessageContaining("总量 1 张");
        NamespaceRequest request = new NamespaceRequest();
        request.setClusterId("c");
        request.setNamespace("demo");
        request.setGpuItems(submitted);
        when(client.gpuOptions(any())).thenReturn(supply.apply(0L));
        assertThatThrownBy(() -> gpu.apply(request,"uid")).hasMessageContaining("总量 0 张");
        verify(client,never()).applyGpuQuotas(any());
    }
}
