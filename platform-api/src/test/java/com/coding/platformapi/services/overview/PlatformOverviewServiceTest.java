package com.coding.platformapi.services.overview;

import com.coding.common.models.k8s.dto.ClusterSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NodeHealthDTO;
import com.coding.common.models.k8s.dto.ResourceCapacityDTO;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.StatusCount;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.models.overview.PlatformOverviewView;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.MiddlewareService;
import com.coding.platformapi.services.NamespaceStatService;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证平台概览的统计范围、资源定位、并发方式与故障降级。 */
class PlatformOverviewServiceTest {

    private final ClusterService clusters = mock(ClusterService.class);
    private final NamespaceStatService stats = mock(NamespaceStatService.class);
    private final MiddlewareService middleware = mock(MiddlewareService.class);
    private final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    private final PlatformAlertEventMapper alerts = mock(PlatformAlertEventMapper.class);
    private final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    private final PlatformUserTenantMapper userTenants = mock(PlatformUserTenantMapper.class);
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final PlatformHealthProbe health = mock(PlatformHealthProbe.class);
    private final NamespaceProtectionProperties protection = new NamespaceProtectionProperties();

    private PlatformOverviewService service;

    @BeforeEach
    void setUp() {
        service = new PlatformOverviewService(clusters, stats, middleware, apps, alerts,
                tenants, userTenants, allocations, health, protection);
        when(health.probe()).thenReturn(new PlatformHealthProbe.ServiceHealth(1, 1, List.of()));
        when(clusters.list()).thenReturn(List.of(cluster("A"), cluster("B")));
    }

    private static K8sCluster cluster(String id) {
        K8sCluster c = new K8sCluster();
        c.setClusterId(id);
        c.setClusterName(id);
        c.setEnabled(1);
        return c;
    }

    private static NodeHealthDTO node(String name, boolean ready) {
        NodeHealthDTO n = new NodeHealthDTO();
        n.setName(name);
        n.setReady(ready);
        return n;
    }

    private static ClusterSnapshotDTO snap(List<String> namespaces) {
        ClusterSnapshotDTO s = new ClusterSnapshotDTO();
        s.setNodeHealth(List.of(node("n1", true), node("n2", true)));
        ResourceCapacityDTO cap = new ResourceCapacityDTO();
        cap.setCpuAllocatable(new BigDecimal("8"));
        cap.setMemoryAllocatable(new BigDecimal("1000"));
        s.setNodeCapacity(cap);
        s.setNamespaceNames(namespaces);
        return s;
    }

    private static NamespaceSnapshotDTO slice(String ns, int running, BigDecimal cpuHard) {
        NamespaceStatDTO st = new NamespaceStatDTO();
        st.setNamespace(ns);
        st.setPodCount(running);
        st.setPodRunning(running);
        st.setCpuRequest(new BigDecimal("1"));
        st.setMemRequest(new BigDecimal("100"));
        st.setCpuLimit(new BigDecimal("12"));
        st.setMemLimit(new BigDecimal("300"));
        st.setQuotaCpuHard(cpuHard);
        NamespaceSnapshotDTO s = new NamespaceSnapshotDTO();
        s.setStat(st);
        return s;
    }

    private static PlatformTenantNamespace alloc(String cluster, String ns) {
        PlatformTenantNamespace a = new PlatformTenantNamespace();
        a.setClusterId(cluster);
        a.setNamespace(ns);
        a.setTenantId("t1");
        return a;
    }

    /** 两个可用集群中一个中间件探测不完整，它的 Pod 仍要统计，中间件总数和明细都要排除它。 */
    @Test
    void mixedUnknownAndReadyUsesTheSameClusterScopeForTotalsAndDrilldown() {
        when(clusters.snapshot("A")).thenReturn(snap(List.of("same", "other")));
        when(clusters.snapshot("B")).thenReturn(snap(List.of("same")));
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(slice("same", 2, null), slice("other", 0, null)));
        when(stats.rows(eq(null), eq("B"), any())).thenReturn(List.of(slice("same", 1, null)));
        when(middleware.liveStatuses("A")).thenReturn(List.of(
                new MiddlewareService.LiveStatus("same", "a", "READY"),
                new MiddlewareService.LiveStatus("other", "a", "UNKNOWN")));
        when(middleware.liveStatuses("B")).thenReturn(List.of(
                new MiddlewareService.LiveStatus("same", "b", "READY"),
                new MiddlewareService.LiveStatus("same", "b", "DEGRADED"),
                new MiddlewareService.LiveStatus("same", "b", "DELETING")));

        PlatformOverviewView view = service.overview();

        assertThat(view.clusters().connected()).isEqualTo(2);
        assertThat(view.clusters().unavailable()).isZero();
        assertThat(view.pods().total()).isEqualTo(3);
        assertThat(view.middleware().total()).isEqualTo(3);
        assertThat(view.byNamespace()).extracting(PlatformOverviewView.NamespaceCounts::clusterId,
                PlatformOverviewView.NamespaceCounts::middlewareNormal,
                PlatformOverviewView.NamespaceCounts::middlewareAbnormal,
                PlatformOverviewView.NamespaceCounts::middlewareProcessing)
                .containsExactly(Tuple.tuple("A", 0L, 0L, 0L), Tuple.tuple("B", 1L, 1L, 1L));
        assertThat(JsonMapper.builder().build().writeValueAsString(view.clusters()))
                .contains("\"middlewareUnavailableNames\":[\"A\"]");
        verify(middleware).liveStatuses("A");
        verify(middleware).liveStatuses("B");
    }

    /** 全部状态均不可用显示缺数，已查明没有实例才显示零。 */
    @Test
    void middlewareUnavailableAndNoInstancesHaveDifferentResults() {
        when(clusters.snapshot("A")).thenReturn(snap(List.of()));
        when(clusters.snapshot("B")).thenReturn(snap(List.of()));
        when(middleware.liveStatuses("A")).thenThrow(new IllegalStateException("status unavailable"));
        when(middleware.liveStatuses("B")).thenReturn(List.of(
                new MiddlewareService.LiveStatus("other", "b", "READY"),
                new MiddlewareService.LiveStatus("busy", "b", "UNKNOWN")), List.of());

        PlatformOverviewView unavailable = service.overview();
        assertThat(unavailable.middleware()).isNull();
        assertThat(unavailable.byNamespace()).isEmpty();
        assertThat(unavailable.clusters().connected()).isEqualTo(2);
        assertThat(unavailable.clusters().middlewareUnavailableNames()).containsExactly("A", "B");
        assertThat(service.overview().middleware().total()).isZero();
    }

    /** 没有 Pod 的真实空间仍能定位中间件，不能遗漏，也不能因两份名单都包含它而重复。 */
    @Test
    void namespaceWithOnlyMiddlewareAppearsExactlyOnce() {
        when(clusters.list()).thenReturn(List.of(cluster("A")));
        when(clusters.snapshot("A")).thenReturn(snap(List.of("cache")));
        when(stats.rows(null, "A", List.of("cache"))).thenReturn(List.of(slice("cache", 0, null)));
        when(middleware.liveStatuses("A")).thenReturn(List.of(new MiddlewareService.LiveStatus("cache", "t", "READY")));

        PlatformOverviewView view = service.overview();

        assertThat(view.middleware().total()).isOne();
        assertThat(view.clusters().middlewareUnavailableNames()).isEmpty();
        assertThat(view.byNamespace()).containsExactly(new PlatformOverviewView.NamespaceCounts(
                "A", "A", "cache", 0, 0, 0, 0, 0, 0, 1, 0, 0));
    }

    /** 缺少定位信息的实例不能只进卡片。集群未配置名称时沿用标识提示缺数范围。 */
    @Test
    void middlewareWithMissingNamespaceCannotCreateAnUnreachableTotal() {
        K8sCluster unnamed = cluster("id-a");
        unnamed.setClusterName(null);
        when(clusters.list()).thenReturn(List.of(unnamed));
        when(clusters.snapshot("id-a")).thenReturn(snap(List.of()));
        when(middleware.liveStatuses("id-a")).thenReturn(List.of(new MiddlewareService.LiveStatus(null, "t", "READY")));

        PlatformOverviewView view = service.overview();

        assertThat(view.clusters().connected()).isOne();
        assertThat(view.clusters().middlewareUnavailableNames()).containsExactly("id-a");
        assertThat(view.middleware()).isNull();
        assertThat(view.byNamespace()).isEmpty();
    }

    /** 统计行的名称可以乱序返回，零值行仍参与命名空间分布，资源卡不显示无资源的明细。 */
    @Test
    void completeUnorderedRowsKeepEmptyNamespacesAndMatchClusterCategories() {
        protection.setProtectedNamespaces(List.of("system"));
        when(clusters.snapshot("A")).thenReturn(snap(List.of("allocated", "system", "free")));
        when(allocations.listAll()).thenReturn(List.of(alloc("A", "allocated"), alloc("A", "system")));
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(
                slice("system", 0, null), slice("free", 0, null), slice("allocated", 0, null)));

        PlatformOverviewView view = service.overview();

        assertThat(view.clusters().connected()).isOne();
        assertThat(view.namespaces()).isEqualTo(new PlatformOverviewView.Namespaces(1, 1, 1));
        assertThat(view.tenants().allocatedNamespaces()).isEqualTo(2);
        assertThat(view.byNamespace()).isEmpty();
        assertThat(view.pods().total()).isZero();
        assertThat(view.applications().total()).isZero();
        assertThat(view.alertsFiring().total()).isZero();
    }

    /** 缺项、重复或错名都不能拼成一份可用快照，即使行数刚好相同。 */
    @ParameterizedTest
    @ValueSource(strings = {
            "nullList", "empty", "missing", "nullRow", "noStat", "duplicate", "foreign", "extra", "error"
    })
    void incompleteClusterIsExcludedFromEverythingIncludingDatabaseCounts(String scenario) {
        when(clusters.snapshot("A")).thenReturn(snap(List.of("one", "two")));
        when(clusters.snapshot("B")).thenReturn(snap(List.of("one")));
        when(stats.rows(eq(null), eq("B"), any())).thenReturn(List.of(slice("one", 3, null)));
        NamespaceSnapshotDTO first = slice("one", 8, BigDecimal.TEN);
        when(stats.rows(eq(null), eq("A"), any())).thenAnswer(call -> switch (scenario) {
            case "nullList" -> null;
            case "empty" -> List.of();
            case "missing" -> List.of(first);
            case "nullRow" -> Arrays.asList(first, null);
            case "noStat" -> List.of(first, new NamespaceSnapshotDTO());
            case "duplicate" -> List.of(first, first);
            case "foreign" -> List.of(first, slice("another", 1, null));
            case "extra" -> List.of(first, slice("two", 1, null), slice("another", 1, null));
            case "error" -> throw new IllegalStateException("read failed");
            default -> throw new AssertionError(scenario);
        });

        PlatformOverviewView view = service.overview();

        assertThat(view.clusters().unavailableIds()).containsExactly("A");
        assertThat(view.clusters().connected()).isOne();
        assertThat(view.pods().total()).isEqualTo(3);
        assertThat(view.nodes().ready()).isEqualTo(2);
        assertThat(view.capacity().cpuAllocatable()).isEqualByComparingTo("8");
        assertThat(view.quota()).isNull();
        assertThat(view.byNamespace()).extracting(PlatformOverviewView.NamespaceCounts::clusterId).containsExactly("B");
        verify(middleware, never()).liveStatuses("A");
        verify(apps, never()).countByStatus(eq("A"), any());
        verify(alerts, never()).countFiringByNamespace(eq("A"), any(), any());
        verify(apps).countByStatus("B", null);
        verify(alerts).countFiringByNamespace("B", null, null);
    }

    /** 已经查到的部分结果不能作为整个平台的总数。未出错的卡片和命名空间定位继续可用。 */
    @ParameterizedTest
    @ValueSource(strings = {"apps", "alerts", "both"})
    void databaseFailureOnlyAffectsItsOwnCard(String failed) {
        when(clusters.snapshot(any())).thenReturn(snap(List.of("demo")));
        when(stats.rows(eq(null), any(), any())).thenReturn(List.of(slice("demo", 2, BigDecimal.TEN)));
        StatusCount ready = new StatusCount();
        ready.setStatus("READY");
        ready.setCount(4);
        when(apps.countByStatus("A", null)).thenReturn(List.of(ready));
        when(alerts.countFiringByNamespace("A", null, null)).thenReturn(List.of(
                new PlatformAlertEventMapper.NamespaceSeverityCount("demo", "critical", 2)));
        if (!"alerts".equals(failed)) {
            when(apps.countByStatus("B", null)).thenThrow(new DataAccessResourceFailureException("app lookup"));
        }
        if (!"apps".equals(failed)) {
            when(alerts.countFiringByNamespace("B", null, null))
                    .thenThrow(new DataAccessResourceFailureException("alert lookup"));
        }

        PlatformOverviewView view = service.overview();

        assertThat(view.clusters().connected()).isEqualTo(2);
        assertThat(view.pods().running()).isEqualTo(4);
        assertThat(view.quota().cpuHard()).isEqualByComparingTo("20");
        if ("apps".equals(failed)) {
            assertThat(view.alertsFiring().total()).isEqualTo(2);
            assertThat(view.alertsFiring().byNamespace()).singleElement()
                    .satisfies(row -> assertThat(row.clusterId()).isEqualTo("A"));
        } else {
            assertThat(view.alertsFiring()).isNull();
        }
        if ("alerts".equals(failed)) {
            assertThat(view.applications().total()).isEqualTo(4);
        } else {
            assertThat(view.applications()).isNull();
        }
    }

    /** 探活与首个集群采样必须重叠。所有依赖调用者身份的采样仍在原线程按集群顺序执行。 */
    @Test
    void healthOverlapsSamplingAndClustersStaySequentialOnTheCallerThread() {
        Thread caller = Thread.currentThread();
        CountDownLatch probing = new CountDownLatch(1);
        CountDownLatch sampling = new CountDownLatch(1);
        when(health.probe()).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isNotSameAs(caller);
            probing.countDown();
            assertThat(sampling.await(5, TimeUnit.SECONDS)).isTrue();
            return new PlatformHealthProbe.ServiceHealth(1, 2, List.of("auth"));
        });
        K8sCluster inactive = cluster("disabled");
        inactive.setEnabled(0);
        when(clusters.list()).thenReturn(List.of(cluster("A"), inactive, cluster("B")));
        when(clusters.snapshot(any())).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            sampling.countDown();
            assertThat(probing.await(5, TimeUnit.SECONDS)).isTrue();
            return snap(List.of("one"));
        });
        when(stats.rows(eq(null), any(), any())).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return List.of(slice("one", 1, null));
        });
        when(middleware.liveStatuses(any())).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return List.of();
        });
        when(apps.countByStatus(any(), any())).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return List.of();
        });
        when(alerts.countFiringByNamespace(any(), any(), any())).thenAnswer(call -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            return List.of();
        });

        PlatformOverviewView view = service.overview();

        assertThat(view.services().down()).containsExactly("auth");
        assertThat(view.clusters().connected()).isEqualTo(2);
        assertThat(view.clusters().unavailable()).isZero();
        verify(clusters, never()).snapshot("disabled");
        InOrder order = Mockito.inOrder(clusters, stats, middleware, apps, alerts);
        order.verify(clusters).snapshot("A");
        order.verify(stats).rows(null, "A", List.of("one"));
        order.verify(middleware).liveStatuses("A");
        order.verify(clusters).snapshot("B");
        order.verify(stats).rows(null, "B", List.of("one"));
        order.verify(middleware).liveStatuses("B");
        order.verify(apps).countByStatus("A", null);
        order.verify(alerts).countFiringByNamespace("A", null, null);
    }

    @Test
    void nodeIssuesIdentifyEachClusterWithNotReadyNodes() {
        ClusterSnapshotDTO a = snap(List.of());
        a.setNodeHealth(List.of(node("worker", false)));
        ClusterSnapshotDTO b = snap(List.of());
        b.setNodeHealth(List.of(node("worker", false), node("worker-2", false), node("control-plane", true)));
        when(clusters.snapshot("A")).thenReturn(a);
        when(clusters.snapshot("B")).thenReturn(b);

        PlatformOverviewView view = service.overview();

        assertThat(view.nodes().notReady()).isEqualTo(3);
        assertThat(view.nodeIssues()).extracting(issue -> issue.clusterId() + ":" + issue.notReady())
                .containsExactlyInAnyOrder("A:1", "B:2");
    }

    @Test
    void unavailableClusterExcludedFromTotals() {
        when(clusters.snapshot("A")).thenReturn(snap(List.of("demo")));
        when(clusters.snapshot("B")).thenReturn(null);
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(slice("demo", 5, null)));

        PlatformOverviewView v = service.overview();

        assertThat(v.clusters().connected()).isEqualTo(1);
        assertThat(v.clusters().unavailable()).isEqualTo(1);
        assertThat(v.clusters().unavailableNames()).containsExactly("B");
        assertThat(v.clusters().unavailableIds()).containsExactly("B");
        assertThat(v.pods().running()).isEqualTo(5);
        assertThat(v.nodes().ready()).isEqualTo(2);
        assertThat(v.nodeIssues()).isEmpty();
        assertThat(v.capacity().cpuAllocatable()).isEqualByComparingTo("8");
        assertThat(v.capacity().cpuRequest()).isEqualByComparingTo("1");
        assertThat(v.capacity().cpuLimit()).isEqualByComparingTo("12");   // limits 合计（可超过可分配 = 超卖）
        assertThat(v.capacity().memLimit()).isEqualByComparingTo("300");
    }

    @Test
    void quotaNullWhenNoNamespaceHasHard() {
        when(clusters.snapshot(any())).thenReturn(snap(List.of("demo")));
        when(stats.rows(eq(null), any(), any())).thenReturn(List.of(slice("demo", 1, null)));

        assertThat(service.overview().quota()).isNull();
    }

    @Test
    void namespacesClassifiedPerCluster() {
        protection.setProtectedNamespaces(List.of("ops-shared"));
        when(clusters.snapshot("A")).thenReturn(snap(List.of("ops-shared", "monitor", "kube-custom")));
        when(clusters.snapshot("B")).thenReturn(null);
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(
                slice("ops-shared", 1, null), slice("monitor", 1, null), slice("kube-custom", 1, null)));
        // 系统名单优先；别的集群同名 ns 的分配行不能影响 A。
        when(allocations.listAll()).thenReturn(List.of(alloc("A", "ops-shared"), alloc("A", "monitor"), alloc("B", "kube-custom")));

        PlatformOverviewView.Namespaces ns = service.overview().namespaces();

        assertThat(ns.system()).isEqualTo(1);
        assertThat(ns.allocated()).isEqualTo(1);
        assertThat(ns.unallocated()).isEqualTo(1);
    }

    @Test
    void allClustersUnavailableGivesNullK8sBlocks() {
        when(clusters.snapshot(any())).thenReturn(null);

        PlatformOverviewView v = service.overview();

        assertThat(v.capacity()).isNull();
        assertThat(v.clusters().unavailable()).isEqualTo(2);
        // 取不到 ≠ 0：前端显示「—」
        assertThat(v.pods()).isNull();
        assertThat(v.workloads()).isNull();
        assertThat(v.nodes()).isNull();
        assertThat(v.namespaces()).isNull();
        assertThat(v.middleware()).isNull();
    }

    @Test
    void appsAndAlertsCountOnlyConnectedClusters() {
        when(clusters.snapshot("A")).thenReturn(snap(List.of("demo")));
        when(clusters.snapshot("B")).thenReturn(null);
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(slice("demo", 1, null)));
        StatusCount ready = new StatusCount();
        ready.setStatus("READY");
        ready.setCount(2);
        when(apps.countByStatus(eq("A"), any())).thenReturn(List.of(ready));
        when(apps.countByStatus(eq("B"), any())).thenReturn(List.of(ready));
        when(apps.countByStatus(eq(null), any())).thenReturn(List.of(ready, ready));

        when(alerts.countFiringByNamespace("A", null, null)).thenReturn(List.of(
                new PlatformAlertEventMapper.NamespaceSeverityCount("demo", "critical", 3)));
        PlatformOverviewView overview = service.overview();

        assertThat(overview.applications().total()).isEqualTo(2);
        assertThat(overview.alertsFiring().total()).isEqualTo(3);
        assertThat(overview.alertsFiring().byNamespace()).singleElement().satisfies(scope -> {
            assertThat(scope.clusterId()).isEqualTo("A");
            assertThat(scope.namespace()).isEqualTo("demo");
        });
        verify(alerts, never()).countFiringByNamespace(eq(null), any(), any());
        verify(alerts, never()).countFiringByNamespace(eq("B"), any(), any());
    }

    @Test
    void byNamespaceSplitsPodBucketsPerClusterAndSkipsEmptyNamespaces() {
        when(clusters.snapshot("A")).thenReturn(snap(List.of("demo", "idle")));
        when(clusters.snapshot("B")).thenReturn(snap(List.of("demo")));
        NamespaceSnapshotDTO busy = slice("demo", 3, null);
        busy.getStat().setPodCount(7);      // 3 running + 1 pending + 1 succeeded + 2 异常
        busy.getStat().setPodPending(1);
        busy.getStat().setPodSucceeded(1);
        busy.setUnhealthyWorkloadCount(2);
        NamespaceSnapshotDTO idle = slice("idle", 0, null);   // 没 Pod、没不健康 → 不出现
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(busy, idle));
        when(stats.rows(eq(null), eq("B"), any())).thenReturn(List.of(slice("demo", 1, null)));

        List<PlatformOverviewView.NamespaceCounts> rows = service.overview().byNamespace();

        assertThat(rows).extracting(PlatformOverviewView.NamespaceCounts::clusterId,
                        PlatformOverviewView.NamespaceCounts::namespace)
                .containsExactly(Tuple.tuple("A", "demo"),
                        Tuple.tuple("B", "demo"));
        PlatformOverviewView.NamespaceCounts a = rows.get(0);
        assertThat(a.running()).isEqualTo(3);
        assertThat(a.pending()).isEqualTo(1);
        assertThat(a.succeeded()).isEqualTo(1);
        assertThat(a.abnormal()).isEqualTo(2);
        assertThat(a.unhealthyWorkloads()).isEqualTo(2);
        assertThat(a.clusterName()).isEqualTo("A");
    }

    @Test
    void byNamespaceIncludesWorkloadsWithNoPods() {
        when(clusters.snapshot("A")).thenReturn(snap(List.of("scaled-down")));
        NamespaceSnapshotDTO stopped = slice("scaled-down", 0, null);
        stopped.getStat().setDeployCount(2);
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(stopped));

        assertThat(service.overview().byNamespace()).singleElement().satisfies(row -> {
            assertThat(row.namespace()).isEqualTo("scaled-down");
            assertThat(row.workloads()).isEqualTo(2);
            assertThat(row.running()).isZero();
        });
    }

    @Test
    void byNamespaceCarriesMiddlewareBucketsIncludingNamespacesWithoutPods() {
        // 中间件台账可能比集群资源快照更新，cache 只出现在实时中间件名单中。
        when(clusters.snapshot("A")).thenReturn(snap(List.of("demo")));
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(slice("demo", 2, null)));
        when(middleware.liveStatuses("A")).thenReturn(List.of(
                new MiddlewareService.LiveStatus("demo", "t1", "FAILED"),
                new MiddlewareService.LiveStatus("demo", "t1", "READY"),
                new MiddlewareService.LiveStatus("demo", "t1", "DEGRADED"),
                new MiddlewareService.LiveStatus("cache", "t1", "CREATING")));

        List<PlatformOverviewView.NamespaceCounts> rows = service.overview().byNamespace();

        assertThat(rows).extracting(PlatformOverviewView.NamespaceCounts::namespace)
                .containsExactly("demo", "cache");
        PlatformOverviewView.NamespaceCounts demo = rows.get(0);
        assertThat(demo.running()).isEqualTo(2);
        assertThat(demo.middlewareNormal()).isEqualTo(1);
        assertThat(demo.middlewareAbnormal()).isEqualTo(2);
        assertThat(demo.middlewareProcessing()).isZero();
        PlatformOverviewView.NamespaceCounts cache = rows.get(1);   // 没有 Pod 快照也要列出（中间件在那）
        assertThat(cache.running()).isZero();
        assertThat(cache.middlewareProcessing()).isEqualTo(1);
    }

    @Test
    void byNamespaceNullWhenNoClusterConnected() {
        when(clusters.snapshot(any())).thenReturn(null);

        assertThat(service.overview().byNamespace()).isNull();
    }

    @Test
    void offlineClusterIsNotSampled() {
        K8sCluster down = cluster("B");
        down.setStatus(K8sCluster.ClusterStatus.ERROR);
        when(clusters.list()).thenReturn(List.of(cluster("A"), down));
        when(clusters.snapshot("A")).thenReturn(snap(List.of("demo")));
        when(stats.rows(eq(null), eq("A"), any())).thenReturn(List.of(slice("demo", 1, null)));

        PlatformOverviewView v = service.overview();

        assertThat(v.clusters().unavailableNames()).containsExactly("B");
        Mockito.verify(clusters, Mockito.never()).snapshot("B");
    }
}
