package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.*;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.*;
import com.coding.platformapi.metrics.ThanosQueryClient;
import com.coding.platformapi.metrics.model.PromResult;
import com.coding.platformapi.middleware.MiddlewareCatalog;
import com.coding.platformapi.services.overview.OverviewPermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证应用监控对租户归属和分配状态的限制。 */
class AppMonitoringServiceTest {
    private final PlatformApplicationMapper apps = mock();
    private final PlatformAppReleaseMapper releases = mock();
    private final PlatformAppDependencyMapper deps = mock();
    private final PlatformMiddlewareInstanceMapper instances = mock();
    private final PlatformTenantNamespaceMapper namespaces = mock();
    private final K8sClusterMapper clusters = mock();
    private final OverviewPermissions perms = mock();
    private final ThanosQueryClient thanos = mock();
    private final MiddlewareService middleware = mock();
    private final AppMonitoringService service = new AppMonitoringService(apps, releases, deps, instances,
            namespaces, clusters, perms, thanos, middleware, new MiddlewareCatalog());
    private final PlatformApplication app = new PlatformApplication();

    @BeforeEach void setUp() {
        app.setId("a"); app.setTenantId("t"); app.setNamespace("ns"); app.setClusterId("c"); app.setSlug("orders");
        when(apps.selectById("a")).thenReturn(app);
        when(apps.selectAccessibleById("a", "t")).thenReturn(app);
        when(namespaces.selectByTenantClusterNs("t", "c", "ns")).thenReturn(new PlatformTenantNamespace());
        K8sCluster cluster = new K8sCluster(); cluster.setClusterName("cluster-one");
        when(clusters.selectByPrimaryKey("c")).thenReturn(cluster);
    }

    @Test void deniesForeignAndUnallocatedNamespaceBeforeQueries() {
        assertThatThrownBy(() -> service.monitor("a","foreign",1)).isInstanceOf(CloudPlatformException.class);
        when(namespaces.selectByTenantClusterNs("t","c","ns")).thenReturn(null);
        assertThatThrownBy(() -> service.monitor("a","t",1)).hasMessageContaining("命名空间");
        verifyNoInteractions(thanos, middleware, releases);
    }

    @Test void keepsLedgerContextWithoutReadingAmbiguousClusterMetrics() {
        when(clusters.hasOverlappingMetricName(eq("c"), eq("cluster-one"), any())).thenReturn(true);
        when(deps.selectByApp("a")).thenReturn(List.of(dependency("cache", "MIDDLEWARE", "shared")));
        AppMonitoringService.View view = service.monitor("a", "t", 6);
        assertThat(view.issues()).anyMatch(issue -> issue.contains("cluster_name"));
        assertThat(view.dependencies().getFirst().status()).isEqualTo("AMBIGUOUS_CLUSTER");
        assertThat(view.data()).isEmpty();
        verifyNoInteractions(middleware, thanos);
    }

    @Test void rejectsUnboundedWindow() {
        assertThatThrownBy(() -> service.monitor("a","t",1000)).hasMessageContaining("时间窗");
        verifyNoInteractions(thanos, releases);
    }

    @Test void batchQueriesBoundTenantAndWorkloadRetainRealZeroAndPartialFailure() {
        PlatformAppRelease live = new PlatformAppRelease();
        live.setSnapshotJson("{\"services\":{\"api\":{\"port\":8080,\"expose\":\"gateway-http\"},\"worker\":{}}}");
        app.setLiveReleaseNo(2);
        when(releases.selectByNo("a",2)).thenReturn(live);
        when(perms.has("tenant:workload:get")).thenReturn(true);
        PromResult<AppMonitoringService.Labels> row = new PromResult<AppMonitoringService.Labels>();
        row.setMetric(new AppMonitoringService.Labels(null,"rps"));
        row.setValues(List.of(List.of("100","0"),List.of("130","NaN")));
        when(thanos.monitor(anyString(),anyLong(),anyLong(),eq(180),anyBoolean(),eq(AppMonitoringService.Labels.class)))
                .thenAnswer(inv -> {
                    String query = inv.getArgument(0);
                    if (query.contains("kube_pod_container_status_restarts_total")) {
                        throw new IllegalStateException("upstream unavailable");
                    }
                    return query.contains("source_workload_namespace") ? List.of(row) : List.of();
                });
        AppMonitoringService.View view = service.monitor("a","t",6);
        assertThat(view.end() - view.start()).isEqualTo(21600);
        assertThat(view.data().get("@app").get("rps")).containsExactly(new AppMonitoringService.Point(100,0));
        assertThat(view.workloads()).extracting(AppMonitoringService.Workload::name).containsExactly("orders-api","orders-worker");
        assertThat(view.issues()).containsExactly("窗口重启数查询失败");
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(thanos,times(4)).monitor(sql.capture(),anyLong(),anyLong(),eq(180),anyBoolean(),eq(AppMonitoringService.Labels.class));
        assertThat(sql.getAllValues()).allMatch(q -> q.contains("cluster_name=\"cluster-one\""));
        assertThat(sql.getAllValues().get(0)).contains("kube_replicaset_owner","owner_name=~\"orders-api|orders-worker\"","namespace=\"ns\"");
        assertThat(sql.getAllValues().get(1)).contains("[21600s]","last_over_time");
        assertThat(sql.getAllValues().get(3)).contains("source_workload=\"external-gateway\"","destination_workload=~\"orders-api\"").doesNotContain("orders-worker");
    }

    @Test void dependenciesRequirePermissionAndResolveSharedInstanceOnlyOnce() {
        PlatformAppDependency shared = dependency("cache","MIDDLEWARE","shared");
        PlatformAppDependency alias = dependency("other","MIDDLEWARE","shared");
        PlatformAppDependency external = dependency("outside","EXTERNAL",null);
        when(deps.selectByApp("a")).thenReturn(List.of(shared,alias,external));
        AppMonitoringService.View denied = service.monitor("a","t",1);
        assertThat(denied.dependencies()).extracting(AppMonitoringService.Dependency::status)
                .containsExactly("FORBIDDEN","FORBIDDEN","EXTERNAL");
        verifyNoInteractions(instances,thanos);
        when(perms.has(OverviewPermissions.MIDDLEWARE_READ)).thenReturn(true);
        PlatformMiddlewareInstance instance =
                new PlatformMiddlewareInstance(); instance.setId("shared"); instance.setCode("redis");
        instance.setTenantId("t"); instance.setClusterId("c"); instance.setNamespace("other-ns");
        instance.setSpecJson("{\"metricsEnabled\":true}");
        when(instances.selectByPrimaryKey("shared")).thenReturn(instance);
        assertThat(service.monitor("a","t",1).dependencies().getFirst().status()).isEqualTo("FORBIDDEN");
        verifyNoInteractions(middleware,thanos);
        when(namespaces.selectByTenantClusterNs("t","c","other-ns")).thenReturn(new PlatformTenantNamespace());
        when(middleware.podNames(instance,true)).thenReturn(List.of("redis-0","redis-1"));
        AppMonitoringService.View data = service.monitor("a","t",1);
        assertThat(data.dependencies().getFirst().metrics()).extracting(AppMonitoringService.Definition::key)
                .containsExactlyInAnyOrder("up","commands","memory");
        verify(middleware).podNames(instance,true);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(thanos).monitor(sql.capture(),anyLong(),anyLong(),eq(30),eq(false),eq(AppMonitoringService.Labels.class));
        assertThat(sql.getValue()).contains("namespace=\"other-ns\"","pod=~\"redis-0|redis-1\"","dep:shared");
    }

    @Test void elasticsearchHealthDistinguishesColorsInTheSameScopedQuery() {
        when(perms.has(OverviewPermissions.MIDDLEWARE_READ)).thenReturn(true);
        when(deps.selectByApp("a")).thenReturn(List.of(dependency("search", "MIDDLEWARE", "es")));
        PlatformMiddlewareInstance instance = new PlatformMiddlewareInstance();
        instance.setId("es"); instance.setCode("elasticsearch"); instance.setTenantId("t");
        instance.setClusterId("c"); instance.setNamespace("ns"); instance.setSpecJson("{\"metricsEnabled\":true}");
        when(instances.selectByPrimaryKey("es")).thenReturn(instance);
        when(middleware.podNames(instance,true)).thenReturn(List.of("es-0"));
        AppMonitoringService.View view = service.monitor("a","t",24);
        assertThat(view.dependencies().getFirst().metrics()).extracting(AppMonitoringService.Definition::key)
                .containsExactly("health", "unassigned", "search");
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(thanos).monitor(sql.capture(),anyLong(),anyLong(),eq(720),eq(false),eq(AppMonitoringService.Labels.class));
        assertThat(sql.getValue()).containsSubsequence("color=\"red\"", "color=\"yellow\"", "color=\"green\"")
                .contains("dep:es", "cluster_name=\"cluster-one\",namespace=\"ns\",pod=~\"es-0\"");
    }

    private PlatformAppDependency dependency(String key, String type, String id) {
        PlatformAppDependency d =
                new PlatformAppDependency(); d.setDepKey(key); d.setType(type); d.setInstanceId(id); return d;
    }

    /** 整次指标查询共用异常边界，坏样本之前的完整序列保留，当前和后续序列不回填。 */
    @Test
    void malformedPointKeepsEarlierSeriesAndStopsOnlyThatQuery() {
        PlatformAppRelease live = new PlatformAppRelease();
        live.setSnapshotJson("{\"services\":{\"api\":{}}}");
        app.setLiveReleaseNo(2);
        when(releases.selectByNo("a", 2)).thenReturn(live);
        when(perms.has("tenant:workload:get")).thenReturn(true);
        PromResult<AppMonitoringService.Labels> first = new PromResult<>();
        first.setMetric(new AppMonitoringService.Labels(null, "first"));
        first.setValues(List.of(List.of("10", "1")));
        PromResult<AppMonitoringService.Labels> broken = new PromResult<>();
        broken.setMetric(new AppMonitoringService.Labels(null, "broken"));
        broken.setValues(List.of(List.of("11", "2"), List.of("12", "bad")));
        PromResult<AppMonitoringService.Labels> last = new PromResult<>();
        last.setMetric(new AppMonitoringService.Labels(null, "last"));
        last.setValues(List.of(List.of("13", "3")));
        when(thanos.monitor(anyString(), anyLong(), anyLong(), anyInt(), anyBoolean(), eq(AppMonitoringService.Labels.class)))
                .thenReturn(List.of(first, broken, last)).thenReturn(List.of());

        AppMonitoringService.View view = service.monitor("a", "t", 6);

        assertThat(view.data().get("@app")).containsOnlyKeys("first");
        assertThat(view.issues()).anyMatch(issue -> issue.endsWith("查询失败"));
    }
}
