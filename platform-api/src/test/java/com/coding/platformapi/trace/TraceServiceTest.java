package com.coding.platformapi.trace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.services.ClusterService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 租户链路边界：列表/服务候选把分配表翻成 Tempo 侧条件；详情在平台侧按 span 过滤
 * （Tempo 的 trace-by-ID 没有「只返回部分 span」的能力）。
 */
class TraceServiceTest {

    private final TempoTraceClient tempo = mock(TempoTraceClient.class);
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final ClusterService clusters = mock(ClusterService.class);
    private final TraceService svc = new TraceService(tempo, allocations, clusters);

    @Test
    void aTenantSearchCarriesItsAllocationPairsAsScopes() {
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(
                alloc("t1", "c1", "movie-ns"), alloc("t1", "c1", "shared")));
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        when(tempo.search(any(), anyList())).thenReturn(List.of());

        svc.search(new TraceSearchRequest(), "t1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TraceScope>> scopes = ArgumentCaptor.forClass(List.class);
        verify(tempo).search(any(), scopes.capture());
        assertThat(scopes.getValue()).containsExactly(
                new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns"),
                new TraceScope("coding-cluster", "shared", "alloc-shared"));
    }

    @Test
    void aPlatformAdminSearchHasNoScope() {
        when(tempo.search(any(), anyList())).thenReturn(List.of());

        svc.search(new TraceSearchRequest(), null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TraceScope>> scopes = ArgumentCaptor.forClass(List.class);
        verify(tempo).search(any(), scopes.capture());
        assertThat(scopes.getValue()).isEmpty();
        verify(clusters, Mockito.never()).requireName(any());
    }

    @Test
    void anAdminCanNarrowToTheTenantPickedInTheTopBar() {
        // 平台管理员（无租户帽）用顶栏选中的租户作为筛选条件 —— 与日志查询同一条规矩
        allocation("t1", "c1", "movie-ns");
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        when(tempo.search(any(), anyList())).thenReturn(List.of());

        TraceSearchRequest req = new TraceSearchRequest();
        req.setTenantId("t1");
        svc.search(req, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TraceScope>> scopes = ArgumentCaptor.forClass(List.class);
        verify(tempo).search(any(), scopes.capture());
        assertThat(scopes.getValue()).containsExactly(new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns"));
    }

    @Test
    void aHattedTenantIgnoresTheTenantIdInTheRequest() {
        allocation("t1", "c1", "movie-ns");
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        when(tempo.search(any(), anyList())).thenReturn(List.of());

        TraceSearchRequest req = new TraceSearchRequest();
        req.setTenantId("t2"); // 试图查别人 → 被帽覆盖
        svc.search(req, "t1");

        verify(allocations).listActiveByTenant("t1");
        verify(allocations, Mockito.never()).listActiveByTenant("t2");
    }

    @Test
    void aTenantDetailOnlyReturnsSpansInsideItsNamespaces() {
        allocation("t1", "c1", "movie-ns");
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        when(tempo.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")).thenReturn(new TraceDetailDTO(
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                List.of(span("s1", "coding-cluster", "movie-ns"), span("s2", "coding-cluster", "other-ns"),
                        span("s3", "coding-cluster", null))));

        TraceDetailDTO out = svc.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "t1");

        assertThat(out.getSpans()).extracting(SpanDTO::getSpanId).containsExactly("s1");
    }

    @Test
    void aDetailWithNoVisibleSpanReadsAsNotFound() {
        allocation("t1", "c1", "movie-ns");
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        SpanDTO old = span("old", "coding-cluster", "movie-ns");
        old.setAllocationId("previous-tenant");
        when(tempo.get("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")).thenReturn(new TraceDetailDTO(
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                List.of(old, span("s1", "coding-cluster", "other-ns"))));

        assertThatThrownBy(() -> svc.get("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "t1"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(10051);
                    assertThat(error.getMsg()).isEqualTo(EnumResponseType.TRACE_NOT_FOUND.getMsg());
                })
                .hasMessageContaining("不存在")
                .hasMessageContaining("无权");
    }

    @Test
    void anEmptyTraceReturnsNoDetailEvenIfTempoReturnedSuccess() {
        allocation("t1", "c1", "movie-ns");
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        String id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        when(tempo.get(id)).thenReturn(new TraceDetailDTO(id, List.of()), new TraceDetailDTO(id, null));

        for (String tenant : new String[]{null, "t1"}) {
            assertThatThrownBy(() -> svc.get(id, tenant))
                    .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                            assertThat(error.getCode()).isEqualTo(10051));
        }
    }

    @Test
    void anAdminDetailIsNotFiltered() {
        when(tempo.get("cccccccccccccccccccccccccccccccc")).thenReturn(new TraceDetailDTO(
                "cccccccccccccccccccccccccccccccc",
                List.of(span("s1", "coding-cluster", "movie-ns"), span("s2", "coding-cluster", "other-ns"))));

        TraceDetailDTO out = svc.get("cccccccccccccccccccccccccccccccc", null);

        assertThat(out.getSpans()).hasSize(2);
        verify(allocations, Mockito.never()).listActiveByTenant(any());
    }

    @Test
    void aTenantWithoutAllocationsIsRejected() {
        when(allocations.listActiveByTenant("t9")).thenReturn(List.of());

        assertThatThrownBy(() -> svc.search(new TraceSearchRequest(), "t9"))
                .hasMessageContaining("当前没有可访问的命名空间");
        assertThatThrownBy(() -> svc.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "t9"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(10008));
        verifyNoInteractions(tempo);
    }

    @Test
    void anIncompleteAllocationCannotBeUsedToLookUpTraceIds() {
        PlatformTenantNamespace row = alloc("t1", "c1", "movie-ns");
        row.setNamespaceUid(null);
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(row));

        assertThatThrownBy(() -> svc.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "t1"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(10008));
        verifyNoInteractions(tempo);
    }

    @Test
    void allocationRowsOfDeletedClustersAreSkipped() {
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(
                alloc("t1", "gone", "dead-ns"), alloc("t1", "c1", "movie-ns")));
        when(clusters.requireName("gone")).thenThrow(new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST));
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        when(tempo.search(any(), anyList())).thenReturn(List.of());

        svc.search(new TraceSearchRequest(), "t1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TraceScope>> scopes = ArgumentCaptor.forClass(List.class);
        verify(tempo).search(any(), scopes.capture());
        assertThat(scopes.getValue()).containsExactly(new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns"));
    }

    /** 仅跳过明确不存在的集群。全部分配失效时不能用空范围查询平台数据。 */
    @Test
    void deletedClusterAloneDoesNotGivePlatformVisibility() {
        allocation("t1", "gone", "dead-ns");
        when(clusters.requireName("gone")).thenThrow(new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST));

        assertThatThrownBy(() -> svc.search(new TraceSearchRequest(), "t1"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE.getCode()));
        verifyNoInteractions(tempo);
    }

    /** 先取到部分分配后数据库失败，也必须在访问 Tempo 前终止，不能返回缺少集群的结果。 */
    @Test
    void databaseOutageDoesNotSilentlyNarrowTraceScope() {
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(
                alloc("t1", "c1", "movie-ns"), alloc("t1", "c2", "order-ns")));
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("cluster read failed");
        when(clusters.requireName("c2")).thenThrow(failure);

        assertThatThrownBy(() -> svc.search(new TraceSearchRequest(), "t1")).isSameAs(failure);
        assertThatThrownBy(() -> svc.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "t1")).isSameAs(failure);
        assertThatThrownBy(() -> svc.serviceNames(null, null, 1L, 2L, null, "t1")).isSameAs(failure);
        verifyNoInteractions(tempo);
    }

    /** 其他平台异常即使提示文本相同，也应保留原错误码。 */
    @Test
    void onlyClusterNotExistIsSkippable() {
        allocation("t1", "c1", "movie-ns");
        CloudPlatformException failure = new CloudPlatformException(EnumResponseType.ERROR, "集群不存在");
        when(clusters.requireName("c1")).thenThrow(failure);

        assertThatThrownBy(() -> svc.search(new TraceSearchRequest(), "t1")).isSameAs(failure);
        verifyNoInteractions(tempo);
    }

    @Test
    void serviceOptionsAreScopedForTenantsToo() {
        allocation("t1", "c1", "movie-ns");
        when(clusters.requireName("c1")).thenReturn("coding-cluster");
        when(tempo.serviceNames(eq("coding-cluster"), ArgumentMatchers.isNull(), eq(1000L), eq(2000L), anyList()))
                .thenReturn(List.of("movie"));

        assertThat(svc.serviceNames("coding-cluster", null, 1000L, 2000L, null, "t1"))
                .containsExactly("movie");
    }

    private void allocation(String tenantId, String clusterId, String namespace) {
        when(allocations.listActiveByTenant(tenantId)).thenReturn(List.of(alloc(tenantId, clusterId, namespace)));
    }

    private static PlatformTenantNamespace alloc(String tenantId, String clusterId, String namespace) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setTenantId(tenantId);
        row.setClusterId(clusterId);
        row.setNamespace(namespace);
        row.setId("alloc-" + namespace);
        row.setNamespaceUid("uid-" + namespace);
        return row;
    }

    private static SpanDTO span(String spanId, String cluster, String namespace) {
        return new SpanDTO(spanId, null, "op", "svc", cluster, namespace, "alloc-" + namespace,
                "1", "2", 1L, "STATUS_CODE_OK", null);
    }
}
