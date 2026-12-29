package com.coding.platformapi.services.overview;

import com.coding.common.models.k8s.dto.ClusterSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NodeHealthDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformPipelineMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.models.overview.CountBreakdown;
import com.coding.platformapi.models.overview.AlertBreakdown;
import com.coding.platformapi.models.overview.AlertBreakdown.NamespaceAlerts;
import com.coding.platformapi.models.overview.PlatformOverviewView.Namespaces;
import com.coding.platformapi.models.overview.PlatformOverviewView.Nodes;
import com.coding.platformapi.models.overview.PlatformOverviewView.Pods;
import com.coding.platformapi.models.overview.PlatformOverviewView.Quota;
import com.coding.platformapi.models.overview.PlatformOverviewView.Workloads;
import com.coding.platformapi.models.overview.ScopeSummaryView;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.MiddlewareService;
import com.coding.platformapi.services.NamespaceStatService;
import com.coding.platformapi.services.TenantOverviewService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.coding.platformapi.services.overview.OverviewPermissions.APPLICATION_READ;
import static com.coding.platformapi.services.overview.OverviewPermissions.MIDDLEWARE_READ;
import static com.coding.platformapi.services.overview.OverviewPermissions.PIPELINE_READ;
import static com.coding.platformapi.services.overview.OverviewPermissions.PLATFORM_ALERT_READ;
import static com.coding.platformapi.services.overview.OverviewPermissions.TENANT_ALERT_LIST;

/**
 * 集群 / 命名空间 / 租户概览页的计数卡（{@link ScopeSummaryView}）。
 * <p>四个计数块各自按原列表页的读权限放行（{@link OverviewPermissions}），没权限 → null。
 * 计数口径与平台总览同一套（{@link OverviewBuckets}），只是范围收窄：集群 = clusterId；
 * 命名空间 = clusterId + 单个 ns；租户 = 分配表里的 (cluster, ns 集合) 逐集群算后相加。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScopeSummaryService {

    private final ClusterService clusters;
    private final NamespaceStatService stats;
    private final MiddlewareService middleware;
    private final PlatformApplicationMapper apps;
    private final PlatformPipelineMapper pipelines;
    private final PlatformAlertEventMapper alerts;
    private final PlatformUserTenantMapper userTenants;
    private final PlatformTenantNamespaceMapper allocations;
    private final TenantOverviewService tenantOverview;
    private final OverviewPermissions permissions;
    private final NamespaceProtectionProperties protection;

    /**
     * 汇总集群范围的数据。
     *
     * @param clusterId 目标集群标识
     */
    public ScopeSummaryView cluster(String clusterId) {
        // 集群索引包含实际存在的空命名空间，资源统计和空间分布共用本轮快照。
        ClusterSnapshotDTO snap = clusters.snapshot(clusterId);
        // 应用、流水线和告警按指定集群查库，快照不可用时仍保留这些独立数据。
        Blocks b = blocks(Map.of(clusterId, ALL), null);
        if (snap == null) {
            // 集群连不上：中间件实时状态必然读不到，不拿台账值冒充「正常」
            b = new Blocks(b.apps, null, b.ci, b.alerts);
        }
        Nodes nodes = null;
        Namespaces namespaces = null;
        if (snap != null) {
            List<NodeHealthDTO> health = orEmpty(snap.getNodeHealth());
            long ready = health.stream().filter(NodeHealthDTO::isReady).count();
            nodes = new Nodes(ready, health.size() - ready);
            // 仅使用当前集群的分配关系，其他集群的同名空间不影响分类。
            Set<String> allocated = orEmpty(allocations.listAll()).stream()
                    .filter(a -> clusterId.equals(a.getClusterId()))
                    .map(PlatformTenantNamespace::getNamespace)
                    .collect(Collectors.toSet());
            // 保护名单优先于分配记录，与平台概览使用相同规则。
            namespaces = NamespaceCategory.count(orEmpty(snap.getNamespaceNames()), allocated, protection);
        }
        return new ScopeSummaryView(b.apps, b.mw, b.ci, b.alerts, null, null, null, nodes, namespaces, null, null);
    }

    /**
     * 汇总命名空间范围的数据。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public ScopeSummaryView namespace(String clusterId, String namespace) {
        Blocks b = blocks(Map.of(clusterId, List.of(namespace)), null);
        Pods pods = null;
        Workloads workloads = null;
        Quota quota = null;
        NamespaceSnapshotDTO row = rowOf(clusterId, namespace);
        NamespaceStatDTO st = row == null ? null : row.getStat();
        if (st != null) {
            long abnormal = Math.max(0, st.getPodCount() - st.getPodRunning() - st.getPodPending() - st.getPodSucceeded());
            pods = new Pods(st.getPodCount(), st.getPodRunning(), st.getPodPending(), st.getPodSucceeded(), abnormal);
            workloads = new Workloads(st.getDeployCount() + st.getStsCount() + st.getDsCount(), row.getUnhealthyWorkloadCount());
            if (st.getQuotaCpuHard() != null || st.getQuotaMemHard() != null) {
                quota = new Quota(st.getQuotaCpuUsed(), st.getQuotaCpuHard(), st.getQuotaMemUsed(), st.getQuotaMemHard());
            }
        }
        return new ScopeSummaryView(b.apps, b.mw, b.ci, b.alerts, pods, workloads, quota, null, null, null, null);
    }

    /**
     * 汇总租户范围的数据。
     *
     * @param tenantId 租户标识
     */
    public ScopeSummaryView tenant(String tenantId) {
        Map<String, List<String>> byCluster = tenantOverview.allocationsByCluster(tenantId);
        Blocks b = blocks(byCluster, tenantId);
        long nsCount = byCluster.values().stream().mapToLong(List::size).sum();
        return new ScopeSummaryView(b.apps, b.mw, b.ci, b.alerts, null, null, null, null, null,
                nsCount, userTenants.countDistinctUsers(tenantId));
    }

    /** {@code namespaces == ALL} 表示"整个集群不按 ns 过滤"（SQL 侧传 null）。 */
    private static final List<String> ALL = List.of("\0all");

    /**
     * 汇总应用、中间件、持续集成和告警的概览分组。
     *
     * @param apps 应用统计
     * @param mw 中间件统计
     * @param ci 流水线统计
     * @param alerts 告警统计
     */
    private record Blocks(CountBreakdown apps, CountBreakdown mw, CountBreakdown ci, AlertBreakdown alerts) {
    }

    /** 按可用权限组织概览中的统计内容。 */
    private Blocks blocks(Map<String, List<String>> byCluster, String tenantId) {
        // 各统计项独立鉴权。没有权限的项跳过查询并返回 null，以区别于有权限但没有数据。
        boolean canApps = permissions.has(APPLICATION_READ);
        boolean canMw = permissions.has(MIDDLEWARE_READ);
        boolean canCi = permissions.has(PIPELINE_READ);
        // 租户告警列表权限和平台告警读取权限满足其一即可统计。
        boolean canAlerts = permissions.has(TENANT_ALERT_LIST) || permissions.has(PLATFORM_ALERT_READ);
        List<CountBreakdown> a = new ArrayList<>(), m = new ArrayList<>(), c = new ArrayList<>();
        List<NamespaceAlerts> al = new ArrayList<>();
        byCluster.forEach((clusterId, nsList) -> {
            // 只有显式的全量范围才转换为不限定命名空间的查询条件。
            Collection<String> ns = nsList == ALL ? null : nsList;
            if (canApps) {
                // 按当前集群对应的命名空间范围分组统计应用状态。
                a.add(OverviewBuckets.applications(orEmpty(apps.countByStatus(clusterId, ns))));
            }
            if (canCi) {
                // 每条流水线只按最近一次运行状态归类，避免历史运行重复计数。
                c.add(OverviewBuckets.pipelines(orEmpty(pipelines.countLatestRunStatus(clusterId, ns))));
            }
            if (canAlerts) {
                // 只汇总仍在触发的告警，查询时同时限定租户和该集群的空间范围。
                al.addAll(OverviewBuckets.namespaceAlerts(clusterId,
                        orEmpty(alerts.countFiringByNamespace(clusterId, ns, tenantId))));
            }
            if (canMw) {
                // 中间件使用实时状态，单个集群查询失败时由该项独立降级。
                m.add(middlewareOf(clusterId, ns, tenantId));
            }
        });
        return new Blocks(canApps ? OverviewBuckets.sum(a) : null, canMw ? OverviewBuckets.sum(m) : null,
                canCi ? OverviewBuckets.sum(c) : null, canAlerts ? OverviewBuckets.alertBreakdown(al) : null);
    }

    /**
     * 按命名空间圈定后再按 tenantId 过滤：V2026_10_31_3 起一个命名空间只归一个租户，这一层只是防御。
     */
    private CountBreakdown middlewareOf(String clusterId, Collection<String> namespaces, String tenantId) {
        try {
            Set<String> nsSet = namespaces == null ? null : new HashSet<>(namespaces);
            Predicate<MiddlewareService.LiveStatus> keep = s ->
                    (nsSet == null || nsSet.contains(s.namespace()))
                            && (tenantId == null || tenantId.equals(s.tenantId()));
            // 先按空间和租户双重筛选集群实时结果，再将可见实例状态归入概览。
            return OverviewBuckets.middleware(orEmpty(middleware.liveStatuses(clusterId)).stream()
                    .filter(keep).map(MiddlewareService.LiveStatus::status).toList());
        } catch (Exception e) {
            log.warn("集群 {} 中间件状态不可用（概览计数不计入），异常类型={}", clusterId, e.getClass().getSimpleName());
            return null;
        }
    }

    private NamespaceSnapshotDTO rowOf(String clusterId, String namespace) {
        try {
            return stats.row(null, clusterId, namespace);
        } catch (Exception e) {
            log.warn("命名空间 {}/{} 切片不可用（概览 Pod/工作负载/配额为「—」），异常类型={}",
                    clusterId, namespace, e.getClass().getSimpleName());
            return null;
        }
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }
}
