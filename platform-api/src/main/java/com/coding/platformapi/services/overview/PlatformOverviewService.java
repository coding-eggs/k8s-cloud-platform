package com.coding.platformapi.services.overview;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ClusterSnapshotDTO;
import com.coding.common.models.k8s.dto.ClusterTotalDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NodeHealthDTO;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.NamespaceSeverityCount;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.StatusCount;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.models.overview.AlertBreakdown;
import com.coding.platformapi.models.overview.AlertBreakdown.NamespaceAlerts;
import com.coding.platformapi.models.overview.CountBreakdown;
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
import com.coding.platformapi.services.MiddlewareService.LiveStatus;
import com.coding.platformapi.services.NamespaceStatMerge;
import com.coding.platformapi.services.NamespaceStatService;
import com.coding.platformapi.services.overview.PlatformHealthProbe.ServiceHealth;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * 平台总览按资源类型汇总启用且采样完整的集群。
 * <p>节点、容量和命名空间取自集群快照，Pod、工作负载和配额与集群概览共用统计行。
 * 中间件实时状态不完整时仅排除该集群的中间件。应用、告警各自查询失败时只留空对应卡片。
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

    /** 保持集群采样顺序，只有取得完整快照的集群才参与资源、应用与告警统计。 */
    public PlatformOverviewView overview() {
        List<K8sCluster> enabled = clusters.list().stream()
                .filter(c -> Integer.valueOf(1).equals(c.getEnabled()))
                .toList();
        // 按集群隔离同名空间，租户卡仍按全部分配记录计数。
        List<PlatformTenantNamespace> allocRows = orEmpty(allocations.listAll());
        Map<String, Set<String>> allocatedByCluster = allocRows.stream()
                .collect(Collectors.groupingBy(PlatformTenantNamespace::getClusterId,
                        Collectors.mapping(PlatformTenantNamespace::getNamespace, Collectors.toSet())));

        // 仅平台服务探活异步运行。各集群仍在请求线程顺序采样，保留当前调用者的身份上下文。
        CompletableFuture<ServiceHealth> services = CompletableFuture.supplyAsync(health::probe);
        ClusterTotals totals = new ClusterTotals();
        List<String> unavailableNames = new ArrayList<>();
        List<String> unavailableIds = new ArrayList<>();
        for (K8sCluster cluster : enabled) {
            // 先确认本集群可以完整计入，再更新跨集群合计，避免失败时留下部分数据。
            ClusterSample sample = collectCluster(cluster);
            if (sample == null) {
                unavailableNames.add(displayName(cluster));
                unavailableIds.add(cluster.getClusterId());
                continue;
            }
            // 仅中间件缺数时仍汇总该集群的节点、容量、命名空间和工作负载。
            Set<String> assigned = allocatedByCluster.getOrDefault(cluster.getClusterId(), Set.of());
            totals.include(cluster, sample, assigned, protection);
        }

        // 采样结束后只查询已连接集群。两个统计项独立降级，各自舍弃失败前取得的部分结果。
        CountBreakdown applications = collectApplications(totals.connectedIds);
        AlertBreakdown firing = collectAlerts(totals.connectedIds);
        boolean hasSamples = !totals.connectedIds.isEmpty();
        Clusters connections = new Clusters(totals.connectedIds.size(), unavailableIds.size(), unavailableNames,
                unavailableIds, totals.versions, totals.middlewareUnavailableNames);
        // 资源总数与下钻明细使用同一批统计行，已确认没有资源的集群仍可显示零值。
        ClusterTotalDTO total = NamespaceStatMerge.total(totals.slices);
        long abnormal = Math.max(0, total.getPodCount() - total.getPodRunning()
                - total.getPodPending() - total.getPodSucceeded());

        // 中间件只合并状态完整的集群，全部缺数时该卡片单独留空。
        CountBreakdown instances = hasSamples ? OverviewBuckets.sum(totals.middleware) : null;
        // 工作负载包含三种控制器，异常数量取完整计数，不受异常名单展示上限影响。
        Workloads workloads = hasSamples ? new Workloads(
                total.getDeploymentCount() + total.getStatefulsetCount() + total.getDaemonsetCount(),
                NamespaceStatMerge.unhealthyTotal(totals.slices)) : null;
        Pods pods = hasSamples ? new Pods(total.getPodCount(), total.getPodRunning(), total.getPodPending(),
                total.getPodSucceeded(), abnormal) : null;
        // 资源请求和限制来自空间统计，分母取同一批集群的节点可分配容量。
        Capacity capacity = hasSamples ? new Capacity(total.getCpuRequest(), totals.cpu, total.getMemRequest(),
                totals.memory, total.getCpuLimit(), total.getMemLimit()) : null;
        Nodes nodes = hasSamples ? new Nodes(totals.ready, totals.notReady) : null;
        Namespaces namespaces = hasSamples ? new Namespaces(totals.allocated, totals.unallocated, totals.system) : null;

        // 采样和两项计数查询结束后再等待探活，租户台账独立于集群连通性。
        return new PlatformOverviewView(services.join(), connections, firing, applications, instances, workloads,
                pods, tenants(allocRows.size()), capacity, nodes, totals.nodeIssues, namespaces, quota(totals.slices),
                hasSamples ? totals.byNamespace : null);
    }

    /**
     * 可用集群的本次采样结果。
     *
     * @param snapshot 节点、可分配容量和命名空间名单
     * @param slices 已逐一核对名单的命名空间统计行
     * @param middleware 按命名空间分组的中间件统计，空映射表示没有实例，null 表示状态不完整
     */
    private record ClusterSample(ClusterSnapshotDTO snapshot, List<NamespaceSnapshotDTO> slices,
                                 Map<String, CountBreakdown> middleware) {
    }

    /** 离线或资源采样不完整时跳过整个集群。中间件状态单独采集，不影响连接判定。 */
    private ClusterSample collectCluster(K8sCluster cluster) {
        // 只跳过明确断开或错误的集群，连接中和未知状态仍尝试读取快照。
        if (isOffline(cluster)) {
            return null;
        }
        String id = cluster.getClusterId();
        ClusterSnapshotDTO snapshot = clusters.snapshot(id);
        if (snapshot == null) {
            return null;
        }

        List<NamespaceSnapshotDTO> slices;
        try {
            // 空空间也应有零值行。名单和统计行必须一一对应，避免遗漏、重复或串入其他空间。
            slices = stats.rows(null, id, snapshot.getNamespaceNames());
            NamespaceStatMerge.requireComplete(snapshot.getNamespaceNames(), slices);
        } catch (RuntimeException e) {
            log.warn("集群 {} 命名空间统计不可用，平台概览跳过该集群，异常类型={}", id, e.getClass().getSimpleName());
            return null;
        }

        Map<String, CountBreakdown> byNamespace = null;
        try {
            // 一次读取生成总数和明细共用的分组，任何空间出现 UNKNOWN 都排除本集群的中间件。
            byNamespace = middlewareByNamespace(middleware.liveStatuses(id));
        } catch (RuntimeException e) {
            log.warn("集群 {} 中间件状态不可用，平台概览保留其他资源统计，异常类型={}", id, e.getClass().getSimpleName());
        }
        return new ClusterSample(snapshot, slices, byNamespace);
    }

    /** 一次请求独享的合计，按集群列表原顺序保留异常节点、缺失项与资源明细。 */
    private static final class ClusterTotals {
        private final List<String> connectedIds = new ArrayList<>();
        private final Map<String, String> versions = new HashMap<>();
        private final List<NamespaceSnapshotDTO> slices = new ArrayList<>();
        private final List<NamespaceCounts> byNamespace = new ArrayList<>();
        private final List<NodeIssue> nodeIssues = new ArrayList<>();
        private final List<CountBreakdown> middleware = new ArrayList<>();
        private final List<String> middlewareUnavailableNames = new ArrayList<>();
        private long ready;
        private long notReady;
        private long allocated;
        private long unallocated;
        private long system;
        private BigDecimal cpu;
        private BigDecimal memory;

        /** 只接收完整的资源采样，避免跨集群合计与明细采用不同范围。 */
        private void include(K8sCluster cluster, ClusterSample sample, Set<String> assigned,
                             NamespaceProtectionProperties protection) {
            String id = cluster.getClusterId();
            ClusterSnapshotDTO snap = sample.snapshot();
            connectedIds.add(id);
            if (snap.getServerVersion() != null) {
                versions.put(id, snap.getServerVersion());
            }
            slices.addAll(sample.slices());

            // 节点卡与异常节点定位共用同一次就绪计数，缺失的容量不补成零。
            List<NodeHealthDTO> nodes = orEmpty(snap.getNodeHealth());
            long healthy = nodes.stream().filter(NodeHealthDTO::isReady).count();
            long unhealthy = nodes.size() - healthy;
            ready += healthy;
            notReady += unhealthy;
            if (unhealthy > 0) {
                nodeIssues.add(new NodeIssue(id, cluster.getClusterName(), unhealthy));
            }
            if (snap.getNodeCapacity() != null) {
                cpu = add(cpu, snap.getNodeCapacity().getCpuAllocatable());
                memory = add(memory, snap.getNodeCapacity().getMemoryAllocatable());
            }

            // 平台和集群概览均优先识别系统空间，再判断当前集群的分配关系。
            Namespaces counts = NamespaceCategory.count(snap.getNamespaceNames(), assigned, protection);
            allocated += counts.allocated();
            unallocated += counts.unallocated();
            system += counts.system();

            // 空名单参与零值统计。状态缺失时合计留空，明细只保留 Pod 和工作负载。
            Map<String, CountBreakdown> groups = sample.middleware();
            if (groups == null) {
                middlewareUnavailableNames.add(displayName(cluster));
                middleware.add(null);
                groups = Map.of();
            } else if (groups.isEmpty()) {
                middleware.add(OverviewBuckets.middleware(List.of()));
            } else {
                middleware.addAll(groups.values());
            }
            byNamespace.addAll(countsOf(cluster, sample.slices(), groups));
        }
    }

    /** 按原顺序归类实例。无法定位命名空间或状态不完整时，整组中间件都不参与平台统计。 */
    private static Map<String, CountBreakdown> middlewareByNamespace(List<LiveStatus> statuses) {
        if (statuses == null) {
            return null;
        }
        Map<String, List<String>> grouped = new LinkedHashMap<>();
        for (LiveStatus row : statuses) {
            if (row == null || row.namespace() == null || row.namespace().isBlank()) {
                return null;
            }
            grouped.computeIfAbsent(row.namespace(), ignored -> new ArrayList<>()).add(row.status());
        }
        Map<String, CountBreakdown> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : grouped.entrySet()) {
            // 复用总览状态归类，某个空间含 UNKNOWN 时不能只留下该集群的其他空间。
            CountBreakdown counts = OverviewBuckets.middleware(entry.getValue());
            if (counts == null) {
                return null;
            }
            if (counts.total() > 0) {
                result.put(entry.getKey(), counts);
            }
        }
        return result;
    }

    /** 按统计行顺序组装资源定位明细。没有资源的空间只计入空间分布。 */
    private static List<NamespaceCounts> countsOf(K8sCluster cluster, List<NamespaceSnapshotDTO> slices,
                                                  Map<String, CountBreakdown> middleware) {
        String id = cluster.getClusterId();
        String name = displayName(cluster);
        Map<String, CountBreakdown> remaining = new LinkedHashMap<>(middleware);
        CountBreakdown empty = OverviewBuckets.middleware(List.of());
        List<NamespaceCounts> out = new ArrayList<>();
        for (NamespaceSnapshotDTO slice : slices) {
            NamespaceStatDTO stat = slice.getStat();
            CountBreakdown instances = remaining.remove(stat.getNamespace());
            long workloads = stat.getDeployCount() + stat.getStsCount() + stat.getDsCount();
            if (stat.getPodCount() == 0 && workloads == 0
                    && slice.getUnhealthyWorkloadCount() == 0 && instances == null) {
                continue;
            }
            Map<String, Long> counts = instances == null ? empty.byStatus() : instances.byStatus();
            long abnormal = Math.max(0, stat.getPodCount() - stat.getPodRunning()
                    - stat.getPodPending() - stat.getPodSucceeded());
            out.add(new NamespaceCounts(id, name, stat.getNamespace(), stat.getPodRunning(), stat.getPodPending(),
                    stat.getPodSucceeded(), abnormal, workloads, slice.getUnhealthyWorkloadCount(),
                    counts.get("NORMAL"), counts.get("ABNORMAL"), counts.get("PROCESSING")));
        }
        // 中间件名单可能比资源快照更新，仅在中间件中出现的空间仍允许定位。
        remaining.forEach((namespace, instances) -> out.add(new NamespaceCounts(id, name, namespace,
                0, 0, 0, 0, 0, 0, instances.byStatus().get("NORMAL"), instances.byStatus().get("ABNORMAL"),
                instances.byStatus().get("PROCESSING"))));
        return out;
    }

    /** 应用统计必须覆盖全部已连接集群，查询失败时不展示部分合计。 */
    private CountBreakdown collectApplications(List<String> connectedIds) {
        if (connectedIds.isEmpty()) {
            return null;
        }
        List<CountBreakdown> parts = new ArrayList<>();
        for (String id : connectedIds) {
            try {
                // 全集群范围按应用状态分组，不限定命名空间。
                List<StatusCount> rows = apps.countByStatus(id, null);
                // 对成功查询但没有应用的集群按空集合统计，查询异常时整张应用卡降级。
                parts.add(OverviewBuckets.applications(orEmpty(rows)));
            } catch (RuntimeException e) {
                log.warn("集群 {} 应用统计失败，平台概览应用卡不可用", id, FailureDiagnostics.diagnostic(e));
                return null;
            }
        }
        return OverviewBuckets.sum(parts);
    }

    /** 告警总数与命名空间明细一起降级，避免用部分集群的告警表示全平台。 */
    private AlertBreakdown collectAlerts(List<String> connectedIds) {
        if (connectedIds.isEmpty()) {
            return null;
        }
        List<NamespaceAlerts> parts = new ArrayList<>();
        for (String id : connectedIds) {
            try {
                // 保留集群标识，确保跨集群的同名空间可分别定位。
                List<NamespaceSeverityCount> rows = alerts.countFiringByNamespace(id, null, null);
                // 告警明细带上所属集群标识，避免将不同集群的同名空间合并。
                parts.addAll(OverviewBuckets.namespaceAlerts(id, orEmpty(rows)));
            } catch (RuntimeException e) {
                log.warn("集群 {} 告警统计失败，平台概览告警卡不可用", id, FailureDiagnostics.diagnostic(e));
                return null;
            }
        }
        return OverviewBuckets.alertBreakdown(parts);
    }

    private static String displayName(K8sCluster cluster) {
        return cluster.getClusterName() == null ? cluster.getClusterId() : cluster.getClusterName();
    }

    /** 探活明确判为断开或错误的集群不再采样。 */
    private static boolean isOffline(K8sCluster cluster) {
        return cluster.getStatus() == K8sCluster.ClusterStatus.DISCONNECTED
                || cluster.getStatus() == K8sCluster.ClusterStatus.ERROR;
    }

    /** 租户、用户和空间分配来自平台台账，不随集群连接情况过滤。 */
    private Tenants tenants(long allocatedNamespaces) {
        // 租户数按平台全量台账计算，不受当前可连接集群集合影响。
        List<PlatformTenant> all = orEmpty(tenants.listAll());
        long on = all.stream().filter(t -> t.getStatus() != null && t.getStatus() == 1).count();
        return new Tenants(all.size(), on, all.size() - on, userTenants.countDistinctUsers(null), allocatedNamespaces);
    }

    /** 分别计算设置了 CPU 或内存上限的空间配额，全部未设置时不展示配额。 */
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
