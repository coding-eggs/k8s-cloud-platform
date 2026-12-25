package com.coding.platformapi.metrics;

import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证指标查询对完整租户范围信息的要求。 */
class TenantMetricScopeTest {
    private final AuthContext auth = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final TenantMetricScope scope = new TenantMetricScope(auth, allocations);

    private PlatformTenantNamespace row(String cluster, String id) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setClusterName(cluster);
        row.setNamespace("movie");
        row.setId(id);
        row.setNamespaceUid("uid" + id);
        return row;
    }

    @Test void usesOnlyCompleteTuplesBeforeRateAndEveryJoin() {
        when(auth.hatTenantId()).thenReturn("t");
        PlatformTenantNamespace missing = row("c", "missing");
        missing.setNamespaceUid(null);
        when(allocations.listActiveByTenant("t")).thenReturn(List.of(row("a", "new"), row("b", "other"), missing));
        String query = scope.restrict(MetricQuery.WORKLOAD_CPU_USED.sql().formatted("a", "movie", "Deployment", "api"));
        assertThat(query).contains("rate(platform_alloc:container_cpu_usage_seconds_total{",
                "platform_alloc:kube_pod_owner{", "cluster_name=\"a\",namespace=\"movie\"")
                .containsSequence("a/movie/new|b/movie/other").doesNotContain("a/movie/other", "missing");
        assertThat(scope.restrict(ExpansionUsage.query("a", "movie"))).contains("platform_alloc:kube_job_owner");
        when(allocations.listActiveByTenant("t")).thenReturn(List.of(missing));
        assertThatThrownBy(() -> scope.restrict(query)).isInstanceOf(IllegalStateException.class);
    }

    @Test void onlyPlatformMayReadRawSeries() {
        assertThatThrownBy(() -> scope.restrict("up")).isInstanceOf(IllegalStateException.class);
        when(auth.isPlatformSide()).thenReturn(true);
        assertThat(scope.restrict("up")).isEqualTo("up");
        assertThatThrownBy(() -> TenantMetricScope.restrict("other{}", "a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void separatesTopologyFromServiceTraffic() {
        for (MetricQuery query : MetricQuery.values()) {
            if (!query.name().startsWith("MESH_TOPOLOGY_")) {
                continue;
            }
            assertThat(TenantMetricScope.restrict(query.sql(), "a/movie/new"))
                    .contains("platform_source_scope", "platform_scope", "platform_edge:");
        }
        assertThat(TenantMetricScope.restrict(AppMonitorQueries.http("a", "movie", List.of("api"), true), "a/movie/new"))
                .contains("platform_alloc:istio_requests_total").doesNotContain("platform_source_scope");
    }

    @Test void recordsWithTrustedNamespaceMetadataAndRejectsSamplesOlderThanNamespace() {
        assertThat(AllocationMetrics.rules().toString()).contains("kube_namespace_created", "kube_namespace_labels",
                "platform_allocation_id", "platform_source_scope", "platform_edge:istio_requests_total",
                "timestamp(container_cpu_usage_seconds_total", "time() - 90", "platform_alloc:mysql_up");
    }
}
