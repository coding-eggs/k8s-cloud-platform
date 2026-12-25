package com.coding.platformapi.services.overview;

import com.coding.common.models.k8s.dto.ClusterSnapshotDTO;
import com.coding.common.models.k8s.dto.ClusterTotalDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NodeHealthDTO;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.models.overview.CountBreakdown;
import com.coding.platformapi.models.overview.AlertBreakdown.NamespaceAlerts;
import com.coding.platformapi.models.overview.PlatformOverviewView;
import com.coding.platformapi.models.overview.PlatformOverviewView.Capacity;
import com.coding.platformapi.models.overview.PlatformOverviewView.Clusters;
import com.coding.platformapi.models.overview.PlatformOverviewView.Namespaces;
import com.coding.platformapi.models.overview.PlatformOverviewView.NamespaceCounts;
import com.coding.platformapi.models.overview.PlatformOverviewView.NodeIssue;
import com.coding.platformapi.models.overview.PlatformOverviewView.Nodes;
import com.coding.platformapi.models.overview.PlatformOverviewView.Pods;
import com.coding.platformapi.models.overview.PlatformOverviewView.Quota;
import com.coding.platformapi.models.overview.PlatformOverviewView.Tenants;
import com.coding.platformapi.models.overview.PlatformOverviewView.Workloads;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.MiddlewareService;
import com.coding.platformapi.services.NamespaceStatMerge;
import com.coding.platformapi.services.NamespaceStatService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import com.coding.platformapi.services.overview.PlatformHealthProbe.ServiceHealth;

/**
 * 平台总览：全部启用集群按资源类型汇总（不按集群拆，看单个集群去集群概览）。
 * <p>集群级事实（节点 / 容量 / ns 名单）取自聚合快照；Pod / 工作负载 / 配额由 ns 切片合并
 * （同 {@code ClusterService.overview} 口径）；应用 / 告警走 DB 计数；中间件走实时状态（45s 缓存）。
 * 某集群快照取不到（或探活已判离线）→ 记为不可用，它的数字（含应用 / 告警）一律不计入合计；
 * 一个可用集群都没有 → 各计数块为 null（前端「—」），不是 0。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformOverviewService {

    private final ClusterService clusters;
    private final NamespaceStatService stats;
    private final MiddlewareService middleware;
    private final PlatformApplicationMapper apps;
    private final PlatformAlertEventMapper alerts;
    private final PlatformTenantMapper tenants;
    private final PlatformUserTenantMapper userTenants;
    private final PlatformTenantNamespaceMapper allocations;
    private final PlatformHealthProbe health;
    private final NamespaceProtectionProperties protection;

    /** 按当前权限汇总平台概览信息。 */
    public PlatformOverviewView overview() {
        List<K8sCluster> enabled = clusters.list().stream()
                .filter(c -> Integer.valueOf(1).equals(c.getEnabled()))
                .toList();
        List<PlatformTenantNamespace> allocRows = orEmpty(allocations.listAll());
        Map<String, Set<String>> allocatedByCluster = allocRows.stream()
                .collect(Collectors.groupingBy(PlatformTenantNamespace::getClusterId,
                        Collectors.mapping(PlatformTenantNamespace::getNamespace, Collectors.toSet())));

        // 健康探测（≤2s）与集群采样并行，不串在后面
        CompletableFuture<ServiceHealth> services = CompletableFuture.supplyAsync(health::probe);

        int connected = 0;
        List<String> connectedIds = new ArrayList<>();
        Map<String, String> versions = new HashMap<>();
        List<String> unavailable = new ArrayList<>();
        List<String> unavailableIds = new ArrayList<>();
        List<NamespaceSnapshotDTO> slices = new ArrayList<>();
        List<NamespaceCounts> byNamespace = new ArrayList<>();
        List<NodeIssue> nodeIssues = new ArrayList<>();
        List<CountBreakdown> mw = new ArrayList<>();
        long ready = 0, notReady = 0, nsAllocated = 0, nsUnallocated = 0, nsSystem = 0;
        BigDecimal cpuAlloc = null, memAlloc = null;

        for (K8sCluster c : enabled) {
            // 探活已判离线的集群直接计不可用：失败的采样不缓存，否则每次刷新都要对它整等一次超时
            ClusterSnapshotDTO snap = isOffline(c) ? null : clusters.snapshot(c.getClusterId());
            List<NamespaceSnapshotDTO> clusterSlices = snap == null ? null : slicesOf(c.getClusterId(), snap);
            // 即使已取得集群快照，命名空间统计读取失败时仍把该集群计为不可用，跳过后续汇总。
            if (clusterSlices == null) {
                unavailable.add(c.getClusterName() == null ? c.getClusterId() : c.getClusterName());
                unavailableIds.add(c.getClusterId());
                continue;
            }
            connected++;
            connectedIds.add(c.getClusterId());
            if (snap.getServerVersion() != null) {
                versions.put(c.getClusterId(), snap.getServerVersion());
            }
            slices.addAll(clusterSlices);
            List<MiddlewareService.LiveStatus> mwStatuses = liveStatusesOf(c.getClusterId());
            byNamespace.addAll(countsOf(c, clusterSlices, mwStatuses));
            long clusterNotReady = 0;
            for (NodeHealthDTO n : orEmpty(snap.getNodeHealth())) {
                if (n.isReady()) {
                    ready++;
                } else {
                    clusterNotReady++;
                }
            }
            if (clusterNotReady > 0) {
                notReady += clusterNotReady;
                nodeIssues.add(new NodeIssue(c.getClusterId(), c.getClusterName(), clusterNotReady));
            }
            if (snap.getNodeCapacity() != null) {
                cpuAlloc = add(cpuAlloc, snap.getNodeCapacity().getCpuAllocatable());
                memAlloc = add(memAlloc, snap.getNodeCapacity().getMemoryAllocatable());
            }
            Set<String> allocated = allocatedByCluster.getOrDefault(c.getClusterId(), Set.of());
            for (String ns : orEmpty(snap.getNamespaceNames())) {
                switch (NamespaceCategory.of(ns, allocated, protection)) {
                    case SYSTEM -> nsSystem++;
                    case ALLOCATED -> nsAllocated++;
                    case UNALLOCATED -> nsUnallocated++;
                }
            }
            mw.add(mwStatuses == null ? null : OverviewBuckets.middleware(
                    mwStatuses.stream().map(MiddlewareService.LiveStatus::status).toList()));
        }

        // 应用 / 告警也只算可用集群（spec：不可用集群不计入任何合计；断开集群的 firing 告警多半已陈旧）
        List<CountBreakdown> appParts = new ArrayList<>();
        List<NamespaceAlerts> alertParts = new ArrayList<>();
        for (String id : connectedIds) {
            appParts.add(OverviewBuckets.applications(orEmpty(apps.countByStatus(id, null))));
            alertParts.addAll(OverviewBuckets.namespaceAlerts(id, orEmpty(alerts.countFiringByNamespace(id, null, null))));
        }

        boolean any = connected > 0;   // 没有任何可用集群 → k8s 侧各块 null（前端「—」），不是 0
        ClusterTotalDTO total = NamespaceStatMerge.total(slices);
        long abnormal = Math.max(0, total.getPodCount() - total.getPodRunning() - total.getPodPending() - total.getPodSucceeded());

        return new PlatformOverviewView(
                services.join(),
                new Clusters(connected, unavailable.size(), unavailable, unavailableIds, versions),
                any ? OverviewBuckets.alertBreakdown(alertParts) : null,
                any ? OverviewBuckets.sum(appParts) : null,
                any ? OverviewBuckets.sum(mw) : null,
                any ? new Workloads(total.getDeploymentCount() + total.getStatefulsetCount() + total.getDaemonsetCount(),
                        NamespaceStatMerge.unhealthyTotal(slices)) : null,
                any ? new Pods(total.getPodCount(), total.getPodRunning(), total.getPodPending(), total.getPodSucceeded(), abnormal) : null,
                tenants(allocRows.size()),
                any ? new Capacity(total.getCpuRequest(), cpuAlloc, total.getMemRequest(), memAlloc,
                        total.getCpuLimit(), total.getMemLimit()) : null,
                any ? new Nodes(ready, notReady) : null,
                nodeIssues,
                any ? new Namespaces(nsAllocated, nsUnallocated, nsSystem) : null,
                quota(slices),
                any ? byNamespace : null);
    }

    /**
     * 一个集群的按 ns 计数行（前端「点异常 → 跳到对应命名空间」用）：Pod 分桶 / 不健康工作负载来自 ns 切片，
     * 中间件分桶来自实时状态（读不到的 UNKNOWN 不计）。Pod、工作负载、中间件全为 0 的 ns 不列出；
     * 只有中间件、没有切片的 ns 也列出（Pod 各项记 0）。
     */
    private static List<NamespaceCounts> countsOf(K8sCluster c, List<NamespaceSnapshotDTO> slices,
                                                  List<MiddlewareService.LiveStatus> mwStatuses) {
        Map<String, long[]> mwByNs = new LinkedHashMap<>();   // [normal, abnormal, processing]
        for (MiddlewareService.LiveStatus m : orEmpty(mwStatuses)) {
            String k = OverviewBuckets.middlewareKey(m.status());
            if (k == null || m.namespace() == null) {
                continue;
            }
            long[] n = mwByNs.computeIfAbsent(m.namespace(), x -> new long[3]);
            n[switch (k) { case "NORMAL" -> 0; case "ABNORMAL" -> 1; default -> 2; }]++;
        }
        String name = c.getClusterName() == null ? c.getClusterId() : c.getClusterName();
        List<NamespaceCounts> out = new ArrayList<>();
        for (NamespaceSnapshotDTO s : slices) {
            NamespaceStatDTO st = s.getStat();
            long[] m = mwByNs.remove(st.getNamespace());
            long workloads = st.getDeployCount() + st.getStsCount() + st.getDsCount();
            if (st.getPodCount() == 0 && workloads == 0 && s.getUnhealthyWorkloadCount() == 0 && m == null) {
                continue;
            }
            m = m == null ? new long[3] : m;
            long abnormal = Math.max(0, st.getPodCount() - st.getPodRunning() - st.getPodPending() - st.getPodSucceeded());
            out.add(new NamespaceCounts(c.getClusterId(), name, st.getNamespace(), st.getPodRunning(), st.getPodPending(),
                    st.getPodSucceeded(), abnormal, workloads, s.getUnhealthyWorkloadCount(), m[0], m[1], m[2]));
        }
        mwByNs.forEach((ns, m) -> out.add(new NamespaceCounts(c.getClusterId(), name, ns, 0, 0, 0, 0, 0, 0, m[0], m[1], m[2])));
        return out;
    }

    /** 探活明确判为断开 / 错误的集群（CONNECTING 与未知状态仍去采样） */
    private static boolean isOffline(K8sCluster c) {
        return c.getStatus() == K8sCluster.ClusterStatus.DISCONNECTED || c.getStatus() == K8sCluster.ClusterStatus.ERROR;
    }

    /** ns 切片；取不到（网关异常）→ null，整个集群按不可用处理（与快照为 null 同语义）。 */
    private List<NamespaceSnapshotDTO> slicesOf(String clusterId, ClusterSnapshotDTO snap) {
        try {
            return orEmpty(stats.rows(null, clusterId, snap.getNamespaceNames())).stream()
                    .filter(Objects::nonNull)
                    .filter(s -> s.getStat() != null)
                    .toList();
        } catch (Exception e) {
            log.warn("集群 {} 的 ns 切片不可用（平台总览按不可用计）：{}", clusterId, e.getMessage());
            return null;
        }
    }

    /** 某集群中间件实时状态；取不到 → null（中间件块不计入该集群）。 */
    private List<MiddlewareService.LiveStatus> liveStatusesOf(String clusterId) {
        try {
            return orEmpty(middleware.liveStatuses(clusterId));
        } catch (Exception e) {
            log.warn("集群 {} 中间件状态不可用（平台总览不计入）：{}", clusterId, e.getMessage());
            return null;
        }
    }

    private Tenants tenants(long allocatedNamespaces) {
        List<PlatformTenant> all = orEmpty(tenants.listAll());
        long on = all.stream().filter(t -> t.getStatus() != null && t.getStatus() == 1).count();
        return new Tenants(all.size(), on, all.size() - on, userTenants.countDistinctUsers(null), allocatedNamespaces);
    }

    private static Quota quota(List<NamespaceSnapshotDTO> slices) {
        BigDecimal cpuUsed = null, cpuHard = null, memUsed = null, memHard = null;
        for (NamespaceSnapshotDTO s : slices) {
            NamespaceStatDTO r = s.getStat();
            // CPU 和内存分别统计。只有设置了对应配额上限的空间才计入该资源的用量和上限。
            if (r.getQuotaCpuHard() != null) {
                cpuHard = add(cpuHard, r.getQuotaCpuHard());
                cpuUsed = add(cpuUsed == null ? BigDecimal.ZERO : cpuUsed, r.getQuotaCpuUsed());
            }
            if (r.getQuotaMemHard() != null) {
                memHard = add(memHard, r.getQuotaMemHard());
                memUsed = add(memUsed == null ? BigDecimal.ZERO : memUsed, r.getQuotaMemUsed());
            }
        }
        return cpuHard == null && memHard == null ? null : new Quota(cpuUsed, cpuHard, memUsed, memHard);
    }

    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        if (b == null) {
            return a;
        }
        return a == null ? b : a.add(b);
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }
}
