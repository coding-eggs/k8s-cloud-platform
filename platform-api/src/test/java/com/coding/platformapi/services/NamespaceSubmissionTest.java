package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import com.coding.data.mapper.auth.NamespaceRequestMapper.ClusterChoice;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.NamespaceRequest.GpuItem;
import com.coding.data.models.auth.NamespaceRequest.QuotaItem;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 固定提交入口的校验顺序、重复提交短路和冲突处理。事务与落库另用真实 Mapper 验证。 */
class NamespaceSubmissionTest {
    // 同一租户、申请人和客户端提交标识必须继续生成相同的申请 ID。
    private static final String REQUEST_ID = "b061119b-9fa2-3787-9f35-dbbf96735cf6";
    private static final GpuItem GPU = new GpuItem("gpu", BigDecimal.ONE, null, null, null, null, null, null, null, null);

    private final AuthContext auth = mock();
    private final NamespaceRequestMapper requests = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final NamespaceService namespaces = mock();
    private final K8sLifecycleClient lifecycle = mock();
    private final K8sComponentClient gpuClient = mock();
    private final NamespaceRequestService service = new NamespaceRequestService(auth, requests, allocations,
            null, namespaces, lifecycle, null, new NamespaceGpuRequests(gpuClient));
    private final PlatformTenantNamespace space = new PlatformTenantNamespace();

    @BeforeEach
    void setUp() {
        when(auth.hatTenantId()).thenReturn("t");
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("alice").build());
        when(requests.clusterChoices()).thenReturn(List.of(new ClusterChoice("c", "集群")));
        when(requests.lockEnabledCluster("c")).thenReturn("c");
        when(lifecycle.namespaceNameAvailable("c", "demo")).thenReturn(true);
        space.setId("space");
        space.setTenantId("t");
        space.setNamespace("allocated");
        space.setClusterId("real");
        space.setLifecycle("ACTIVE");
        space.setExpiresAt(Long.MAX_VALUE - 1);
        when(allocations.selectByPrimaryKey("space")).thenReturn(space);
    }

    private NamespaceRequest form(String kind) {
        NamespaceRequest request = new NamespaceRequest();
        request.setId("client-submit-01");
        request.setPurpose("测试");
        request.setKind(kind);
        request.setClusterId("c");
        request.setNamespace("demo");
        request.setAllocationId("space");
        request.setPreviousExpiresAt(1L);
        return request;
    }

    /** 每条拒绝路径都要向调用方保留原错误，且不能提交待审批记录。 */
    private void rejected(NamespaceRequest request, String reason) {
        assertThatThrownBy(() -> service.submit(request))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(reason);
        verify(requests, never()).insert(any());
    }

    @Test
    void missingTenantAndMalformedInputStopBeforeLookup() {
        NamespaceRequest request = form("OPEN");
        request.setId("short");
        rejected(request, "提交标识");
        request = form("OPEN");
        request.setPurpose("  ");
        rejected(request, "申请原因");
        request.setPurpose("x".repeat(1001));
        rejected(request, "申请原因");
        when(auth.hatTenantId()).thenReturn(null);
        rejected(form("OPEN"), "租户身份");
        verifyNoInteractions(requests, allocations, lifecycle);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "EXEC_CLOSED"})
    void resubmissionLocksSourceBeforeCheckingNameAndLockingCluster(String status) {
        NamespaceRequest request = form("OPEN");
        request.setSourceRequestId("source");
        NamespaceRequest source = form("OPEN");
        source.setStatus(status);
        source.setTenantId("t");
        source.setApplicant("alice");
        when(requests.lock("source")).thenReturn(source);

        service.submit(request);

        // 先查重，再锁原申请。集群名称检查应在集群行锁之前，查同名申请应在锁后。
        InOrder order = inOrder(requests, namespaces, lifecycle, allocations);
        order.verify(requests).submitted(REQUEST_ID);
        order.verify(requests).lock("source");
        order.verify(requests).clusterChoices();
        order.verify(namespaces).assertTenantNamespaceName("demo");
        order.verify(lifecycle).namespaceNameAvailable("c", "demo");
        order.verify(requests).lockEnabledCluster("c");
        order.verify(requests).openInProgress("c", "demo");
        order.verify(allocations).selectByClusterAndNs("c", "demo");
        order.verify(requests).insert(request);
        assertThat(request.getAllocationId()).isNull();
        assertThat(request.getPreviousExpiresAt()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"other,alice,OPEN,REJECTED", "t,bob,OPEN,REJECTED", "t,alice,RENEW,REJECTED",
            "t,alice,OPEN,PENDING", "t,alice,OPEN,EXEC_FAILED"})
    void incompatibleSourceCannotEnterTheOpenFlow(String tenant, String actor, String kind, String status) {
        NamespaceRequest source = form(kind);
        source.setTenantId(tenant);
        source.setApplicant(actor);
        source.setStatus(status);
        when(requests.lock("source")).thenReturn(source);
        NamespaceRequest request = form("OPEN");
        request.setSourceRequestId("source");

        rejected(request, "重新提交");
        verifyNoInteractions(lifecycle, allocations);
    }

    @Test
    void missingSourceIsRejectedBeforeCheckingRequestKind() {
        NamespaceRequest request = form("unknown");
        request.setSourceRequestId("missing");
        rejected(request, "重新提交");
        rejected(form("unknown"), "申请类型无效");
    }

    @Test
    void sameRequestFoundUnderClusterLockMustMatchExistingContent() {
        NamespaceRequest existing = form("OPEN");
        existing.setTenantId("t");
        existing.setApplicant("alice");
        when(requests.openInProgress("c", "demo")).thenReturn(REQUEST_ID);
        when(requests.lock(REQUEST_ID)).thenReturn(existing);

        service.submit(form("OPEN"));
        NamespaceRequest changed = form("OPEN");
        changed.setPurpose("修改原因");
        rejected(changed, "提交标识");

        verifyNoInteractions(allocations, gpuClient);
        verify(requests, never()).insert(any());
    }

    @Test
    void clusterDisabledAfterCheckingNamePreventsFurtherLookups() {
        when(requests.lockEnabledCluster("c")).thenReturn(null);
        rejected(form("OPEN"), "目标集群不可用");
        verify(requests, never()).openInProgress(any(), any());
        verifyNoInteractions(allocations);
    }

    @Test
    void unknownClusterDoesNotReachExecutionPlaneOrAcquireLock() {
        NamespaceRequest request = form("OPEN");
        request.setClusterId("unknown");
        rejected(request, "请选择已启用的目标集群");
        verifyNoInteractions(lifecycle, namespaces);
        verify(requests, never()).lockEnabledCluster(any());
    }

    @Test
    void existingAllocationBlocksOpenEvenWhenClusterReportsNameAvailable() {
        when(allocations.selectByClusterAndNs("c", "demo")).thenReturn(List.of(space));
        rejected(form("OPEN"), "已有分配或开通申请");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXPAND", "RENEW"})
    void foreignOrMissingAllocationStopsBeforeQuotaLookup(String kind) {
        NamespaceRequest request = form(kind);
        request.setGpuItems(List.of(GPU));
        space.setTenantId("other");
        rejected(request, "空间分配不存在");
        request = form(kind);
        request.setAllocationId("missing");
        rejected(request, "空间分配不存在");
        verifyNoInteractions(lifecycle, gpuClient);
    }

    @Test
    void renewalRequiresLaterDateAndRejectsBothQuotaTypes() {
        NamespaceRequest request = form("RENEW");
        rejected(request, "更晚的续期日期");
        request.setExpiresAt(space.getExpiresAt());
        rejected(request, "更晚的续期日期");
        request.setExpiresAt(Long.MAX_VALUE);
        request.setQuotaItems(List.of(new QuotaItem("pods", null, BigDecimal.ONE, null)));
        rejected(request, "申请类型与配额内容不符");
        request.setGpuItems(List.of(GPU));
        rejected(request, "续期申请不能修改 GPU 配额");
        verifyNoInteractions(gpuClient);
    }

    @Test
    void expansionRequiresActiveUnexpiredSpaceAndAtLeastOneQuota() {
        space.setLifecycle("STOPPING");
        rejected(form("EXPAND"), "分配已到期或正在回收");
        space.setLifecycle("ACTIVE");
        space.setExpiresAt(1L);
        rejected(form("EXPAND"), "分配已到期或正在回收");
        space.setExpiresAt(null);
        rejected(form("EXPAND"), "申请类型与配额内容不符");
    }

    @ParameterizedTest
    @CsvSource({",2", "-1,2", "2,2", "3,2"})
    void expansionNeedsNonNegativeBaselineAndStrictIncrease(BigDecimal baseline, BigDecimal target) {
        NamespaceRequest request = form("EXPAND");
        request.setQuotaItems(List.of(new QuotaItem("pods", baseline, target, null)));
        rejected(request, "扩容目标必须高于当前上限");
    }

    @ParameterizedTest
    @CsvSource({"requestsCpu,0,配额必须为正数", "limitsCpu,0.0001,符合该资源的单位",
            "requestsMemory,1.5,符合该资源的单位", "pods,2147483648,数量配额超出范围"})
    void legacySingleQuotaStillChecksUnitsAndBounds(String key, BigDecimal amount, String reason) {
        NamespaceRequest request = form("OPEN");
        request.setQuotaKey(key);
        request.setTargetValue(amount);
        rejected(request, reason);
    }

    @Test
    void expiryAndMixedFormatsFailBeforeGpuLookup() {
        NamespaceRequest request = form("OPEN");
        request.setExpiresAt(1L);
        request.setGpuItems(List.of(GPU));
        request.setQuotaItems(List.of());
        request.setQuotaKey("pods");
        rejected(request, "申请期限已过");
        request = form("OPEN");
        request.setGpuItems(List.of(GPU));
        request.setQuotaItems(List.of());
        request.setQuotaKey("pods");
        rejected(request, "同一种提交格式");
        verifyNoInteractions(gpuClient);
    }

    @Test
    void gpuSnapshotIsValidatedBeforeIndividualOrdinaryQuotaItems() {
        NamespaceRequest request = form("EXPAND");
        request.setQuotaItems(List.of(new QuotaItem("unknown", null, null, null)));
        request.setGpuItems(List.of(GPU));
        when(gpuClient.gpuOptions(new GpuNamespaceQuota.Query("real", "allocated")))
                .thenReturn(new GpuRequestOptions("uid", 1, "NEW", List.of()));
        rejected(request, "规格没有可执行的分项额度");
    }

    @Test
    void openRejectsDuplicateUnknownOrPreexistingQuota() {
        QuotaItem pods = new QuotaItem("pods", null, BigDecimal.TEN, null);
        NamespaceRequest request = form("OPEN");
        request.setQuotaItems(List.of(pods, pods));
        rejected(request, "配额项无效或重复");
        request = form("OPEN");
        request.setQuotaItems(List.of(new QuotaItem("other", null, BigDecimal.TEN, null)));
        rejected(request, "配额项无效或重复");
        request = form("OPEN");
        request.setQuotaItems(List.of(new QuotaItem("pods", BigDecimal.ONE, BigDecimal.TEN, null)));
        rejected(request, "开通申请无需填写原配额");
    }

    @ParameterizedTest
    @CsvSource({"other,alice", "t,bob", ","})
    void duplicateWithoutMatchingOwnerPropagatesOriginalFailure(String tenant, String applicant) {
        NamespaceRequest request = form("OPEN");
        DuplicateKeyException duplicate = new DuplicateKeyException("conflict");
        when(requests.insert(request)).thenThrow(duplicate);
        if (tenant != null) {
            NamespaceRequest existing = form("OPEN");
            existing.setTenantId(tenant);
            existing.setApplicant(applicant);
            when(requests.lock(REQUEST_ID)).thenReturn(existing);
        }

        assertThatThrownBy(() -> service.submit(request)).isSameAs(duplicate);
        verify(requests).lock(REQUEST_ID);
    }
}
