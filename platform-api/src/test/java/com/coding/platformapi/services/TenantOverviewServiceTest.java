package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.TenantClusterSummaryDTO;
import com.coding.common.models.k8s.dto.TenantOverviewDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sNamespaceStatClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TenantOverviewService}：租户概览的编排规则（spec §5 / §7 / §10）。
 * <p>四件事在这里钉死：
 * <ol>
 *   <li><b>范围取自分配表</b>：只统计本租户的 (集群, 命名空间)，不读别人的。</li>
 *   <li><b>跨集群求和 / 逐集群小计</b>：合计 = 本页各行相加。</li>
 *   <li><b>逐集群降级</b>：一个集群不可用（网关异常）不拖垮整页，进 {@code unavailableClusters}，其余照常出数。</li>
 *   <li><b>配额口径</b>：三档判定复用 {@link QuotaClassifier}；hard/used 只累加有配额的行。</li>
 * </ol>
 * platform-api <b>不依赖 k8s-core</b>，夹具就地用 {@link NamespaceSnapshotDTO} + {@link NamespaceStatDTO} 手工构造。
 */
class TenantOverviewServiceTest {

    private final PlatformTenantNamespaceMapper allocationMapper = mock(PlatformTenantNamespaceMapper.class);
    private final K8sNamespaceStatClient client = mock(K8sNamespaceStatClient.class);
    private final NamespaceStatService statService = new NamespaceStatService(mock(RedisJsonCache.class), client, mock(AuthContext.class));
    private final PermissionRegistry permissions = new PermissionRegistry(List.of(
            new PermissionRegistry.Rule(PlatformServices.API, "POST", "/tenant/overview", "tenant:overview:view"),
            new PermissionRegistry.Rule(PlatformServices.API, "POST", "/tenant/overview/breakdown", "tenant:overview:view")));
    private final NamespaceProtectionProperties protection = new NamespaceProtectionProperties();
    private final PlatformPermissionMapper permissionMapper = mock();
    private final TenantOverviewService svc = new TenantOverviewService(
            allocationMapper, permissions, statService, protection, permissionMapper);

    @BeforeEach
    void matchingOverviewPermissions() {
        List<PlatformPermission> rows = permissions.rules().stream().map(rule -> {
            PlatformPermission row = new PlatformPermission();
            row.setDomain("API");
            row.setService(rule.service());
            row.setAction(rule.method());
            row.setResource(rule.pattern());
            row.setCode(rule.code());
            return row;
        }).toList();
        when(permissionMapper.selectAllActive()).thenReturn(rows);
    }

    @Test
    void only_the_tenants_namespaces_are_counted() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c1", "team-b")));
        when(client.row("t1", "c1", "team-a")).thenReturn(snap("team-a", 1, "2", "4Gi"));
        when(client.row("t1", "c1", "team-b")).thenReturn(snap("team-b", 3, "1", "1Gi"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getTotal().getPodCount()).isEqualTo(4);
        assertThat(out.getTotal().getCpuRequest()).isEqualByComparingTo("3");
        assertThat(out.getClusters()).singleElement()
                .satisfies(c -> assertThat(c.getNamespaceCount()).isEqualTo(2));
        assertThat(out.getUnavailableClusters()).isEmpty();
    }

    @Test
    void totals_sum_across_clusters() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c2", "team-c")));
        when(client.row("t1", "c1", "team-a")).thenReturn(snap("team-a", 1, "2", "4Gi"));
        when(client.row("t1", "c2", "team-c")).thenReturn(snap("team-c", 3, "1", "1Gi"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getTotal().getPodCount()).isEqualTo(4);
        assertThat(out.getTotal().getCpuRequest()).isEqualByComparingTo("3");
        assertThat(out.getTotal().getNamespaceCount()).isEqualTo(2);
        assertThat(out.getClusters()).extracting(TenantClusterSummaryDTO::getClusterId).containsExactly("c1", "c2");
        assertThat(out.getClusters()).allSatisfy(c -> assertThat(c.isAvailable()).isTrue());
    }

    @Test
    void one_cluster_being_down_marks_it_unavailable_without_failing_the_page() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c2", "team-c")));
        when(client.row("t1", "c1", "team-a")).thenReturn(snap("team-a", 1, "1", "1Gi"));
        when(client.row("t1", "c2", "team-c")).thenThrow(new RuntimeException("cluster down"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getUnavailableClusters()).containsExactly("c2");
        assertThat(out.getTotal().getPodCount()).isEqualTo(1);          // 其余集群照常出数
        assertThat(out.getClusters()).filteredOn(c -> "c2".equals(c.getClusterId()))
                .singleElement().satisfies(c -> {
                    assertThat(c.isAvailable()).isFalse();
                    assertThat(c.getTotal()).isNull();                  // 不可用 → 小计 null，前端显示「—」
                    assertThat(c.getNamespaceCount()).isEqualTo(1);     // 范围仍来自分配表
                });
    }

    @Test
    void namespaces_without_quota_are_reported() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c1", "team-b")));
        when(client.row("t1", "c1", "team-a")).thenReturn(snapWithQuota("team-a", "2", "4Gi"));
        when(client.row("t1", "c1", "team-b")).thenReturn(snapNoQuota("team-b"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getNamespacesWithoutQuota()).containsExactly("team-b");
        assertThat(out.getNamespacesPartialQuota()).isEmpty();
        assertThat(out.getQuotaCpuHard()).isEqualByComparingTo("2");    // 只累加有配额的行
    }

    @Test
    void protected_namespace_without_quota_is_not_reported_but_coverage_is_incomplete() {
        protection.setProtectedNamespaces(List.of("ops-shared"));
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "ops-shared"), alloc("c1", "team-a")));
        when(client.row("t1", "c1", "ops-shared")).thenReturn(snapNoQuota("ops-shared"));
        when(client.row("t1", "c1", "team-a")).thenReturn(snapWithQuota("team-a", "2", "4Gi"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getNamespacesWithoutQuota()).isEmpty();
        assertThat(out.isRequestsQuotaCoverageIncomplete()).isTrue();
        assertThat(out.getTotal().getNamespaceCount()).isEqualTo(2);
        assertThat(out.getQuotaCpuHard()).isEqualByComparingTo("2");
    }

    @Test
    void partial_quota_namespaces_are_reported_and_totals_skip_missing_keys() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-p")));
        when(client.row("t1", "c1", "team-p")).thenReturn(snapPartialQuota("team-p", "4"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getNamespacesPartialQuota()).containsExactly("team-p");
        assertThat(out.getNamespacesWithoutQuota()).isEmpty();
        assertThat(out.getQuotaCpuHard()).isEqualByComparingTo("4");
        assertThat(out.getQuotaMemHard()).isNull();                     // 该行没有 memory 配额 → 合计保持 null
    }

    @Test
    void limits_quota_totals_sum_only_rows_that_set_it() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c1", "team-b")));
        NamespaceSnapshotDTO a = snapWithQuota("team-a", "2", "4Gi");
        a.getStat().setQuotaLimitCpuHard(new BigDecimal("4"));
        a.getStat().setQuotaLimitCpuUsed(new BigDecimal("3"));
        NamespaceSnapshotDTO b = snapWithQuota("team-b", "1", "2Gi");   // 没设 limits 配额
        when(client.row("t1", "c1", "team-a")).thenReturn(a);
        when(client.row("t1", "c1", "team-b")).thenReturn(b);

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getQuotaLimitCpuHard()).isEqualByComparingTo("4");
        assertThat(out.getQuotaLimitCpuUsed()).isEqualByComparingTo("3");
        assertThat(out.getQuotaLimitMemHard()).isNull();                // 谁都没设 → null，不是 0
        assertThat(out.getQuotaCpuHard()).isEqualByComparingTo("3");    // requests 配额照旧
    }

    @Test
    void sampled_at_is_the_oldest_row_on_the_page() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c1", "team-b")));
        when(client.row("t1", "c1", "team-a")).thenReturn(snapAt("team-a", 5_000L));
        when(client.row("t1", "c1", "team-b")).thenReturn(snapAt("team-b", 1_000L));

        assertThat(svc.overview("t1").getSampledAt()).isEqualTo(1_000L);
    }

    @Test
    void a_null_slice_from_the_gateway_does_not_blow_up_the_page() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "team-a"), alloc("c1", "team-b")));
        when(client.row("t1", "c1", "team-a")).thenReturn(snap("team-a", 1, "1", "1Gi"));
        when(client.row("t1", "c1", "team-b")).thenReturn(null);

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getTotal().getPodCount()).isEqualTo(1);          // 只算非 null 的那条
        assertThat(out.getUnavailableClusters()).isEmpty();             // null 不是"集群不可用"
        assertThat(out.getClusters().getFirst().getNamespaceErrors()).containsOnlyKeys("team-b");
    }

    @Test
    void deniedQuotaDoesNotHideOtherNamespacesOrRevealClusterDetails() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(
                alloc("c1", "a"), alloc("c1", "b"), alloc("c1", "c")));
        when(client.row("t1", "c1", "a")).thenReturn(snapWithQuota("a", "4", "2Gi"));
        when(client.row("t1", "c1", "b")).thenThrow(new CloudPlatformException(
                EnumResponseType.K8S_RBAC_FORBIDDEN, "system:serviceaccount:private cannot list resource \"resourcequotas\""));
        when(client.row("t1", "c1", "c")).thenReturn(snapWithQuota("c", "1", "4Gi"));

        TenantOverviewDTO out = svc.overview("t1");

        assertThat(out.getUnavailableClusters()).isEmpty();
        TenantClusterSummaryDTO cluster = out.getClusters().getFirst();
        assertThat(cluster.isAvailable()).isTrue();
        assertThat(cluster.getNamespaceCount()).isEqualTo(3);
        assertThat(cluster.getTotal().getNamespaceCount()).isEqualTo(2);
        assertThat(cluster.getNamespaceErrors()).containsOnlyKeys("b");
        assertThat(cluster.getNamespaceErrors().get("b")).contains("配额").doesNotContain("private");
        assertThat(out.getQuotaCpuHard()).isEqualByComparingTo("5");
        assertThat(out.getNamespacesWithoutQuota()).isEmpty();
        assertThat(out.isRequestsQuotaCoverageIncomplete()).isTrue();
        assertThat(out.getBreakdown()).extracting(r -> r.getSnapshot().getStat().getNamespace()).containsExactly("a", "c");
        verify(client).row("t1", "c1", "b");
        assertThat(svc.breakdown("t1")).isEqualTo(out.getBreakdown());
    }

    @Test
    void unreachableClusterDoesNotTriggerTimeoutForEveryNamespace() {
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "a"), alloc("c1", "b")));
        when(client.row("t1", "c1", "a")).thenThrow(new CloudPlatformException(
                EnumResponseType.ERROR, "The timeout period of 10000ms has been exceeded for server private"));

        TenantOverviewDTO out = svc.overview("t1");

        verify(client, never()).row("t1", "c1", "b");
        assertThat(out.getUnavailableClusters()).containsExactly("c1");
        assertThat(out.getClusters().getFirst().getNamespaceErrors()).containsOnlyKeys("a", "b")
                .allSatisfy((ns, reason) -> assertThat(reason).contains("超时").doesNotContain("private"));
        assertThat(out.getBreakdown()).isEmpty();
    }

    @Test
    void independentBreakdownPermissionRequiresItsOwnEndpoint() {
        permissions.replaceRules(List.of(
                new PermissionRegistry.Rule(PlatformServices.API, "POST", "/tenant/overview", "tenant:overview:view"),
                new PermissionRegistry.Rule(PlatformServices.API, "POST", "/tenant/overview/breakdown", "platform:allocation:list")));
        when(allocationMapper.listActiveByTenant("t1")).thenReturn(List.of(alloc("c1", "a")));
        when(client.row("t1", "c1", "a")).thenReturn(snapNoQuota("a"));
        assertThat(svc.overview("t1").getBreakdown()).isNull();
    }

    // ---- 夹具（platform-api 不依赖 k8s-core，就地构造） ----

    private static PlatformTenantNamespace alloc(String clusterId, String namespace) {
        PlatformTenantNamespace a = new PlatformTenantNamespace();
        a.setId("allocation-" + namespace);
        a.setTenantId("t1");
        a.setClusterId(clusterId);
        a.setNamespace(namespace);
        return a;
    }

    private static NamespaceSnapshotDTO base(String ns) {
        NamespaceSnapshotDTO s = new NamespaceSnapshotDTO();
        NamespaceStatDTO stat = new NamespaceStatDTO();
        stat.setNamespace(ns);
        stat.setCpuRequest(BigDecimal.ZERO);
        stat.setMemRequest(BigDecimal.ZERO);
        stat.setCpuLimit(BigDecimal.ZERO);
        stat.setMemLimit(BigDecimal.ZERO);
        s.setStat(stat);
        s.setAbnormalPodReasonCounts(new LinkedHashMap<>());
        s.setAbnormalPods(List.of());
        s.setUnhealthyWorkloads(List.of());
        return s;
    }

    private static NamespaceSnapshotDTO snap(String ns, int pods, String cpu, String mem) {
        NamespaceSnapshotDTO s = base(ns);
        s.getStat().setPodCount(pods);
        s.getStat().setCpuRequest(new BigDecimal(cpu));
        s.getStat().setMemRequest(quantity(mem));
        return s;
    }

    private static NamespaceSnapshotDTO snapWithQuota(String ns, String cpuHard, String memHard) {
        NamespaceSnapshotDTO s = base(ns);
        s.getStat().setQuotaCpuHard(new BigDecimal(cpuHard));
        s.getStat().setQuotaMemHard(quantity(memHard));
        s.getStat().setQuotaCpuUsed(new BigDecimal(cpuHard));
        s.getStat().setQuotaMemUsed(quantity(memHard));
        return s;
    }

    private static NamespaceSnapshotDTO snapNoQuota(String ns) {
        return base(ns);   // 配额列全 null → QuotaClassifier → MISSING
    }

    private static NamespaceSnapshotDTO snapPartialQuota(String ns, String cpuHard) {
        NamespaceSnapshotDTO s = base(ns);
        s.getStat().setQuotaCpuHard(new BigDecimal(cpuHard));   // 只有 cpu，缺 memory
        return s;
    }

    private static NamespaceSnapshotDTO snapAt(String ns, long sampledAt) {
        NamespaceSnapshotDTO s = base(ns);
        s.setSampledAt(sampledAt);
        return s;
    }

    /** 允许 "4Gi" 这类式子（Gi → 字节），其余按普通十进制解析。 */
    private static BigDecimal quantity(String q) {
        if (q == null) {
            return null;
        }
        if (q.endsWith("Gi")) {
            return new BigDecimal(q.substring(0, q.length() - 2))
                    .multiply(BigDecimal.valueOf(1024L * 1024 * 1024));
        }
        return new BigDecimal(q);
    }
}
