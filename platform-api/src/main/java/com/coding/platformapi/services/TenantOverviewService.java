package com.coding.platformapi.services;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NamespaceStatEntry;
import com.coding.common.models.k8s.dto.QuotaState;
import com.coding.common.models.k8s.dto.TenantClusterSummaryDTO;
import com.coding.common.models.k8s.dto.TenantOverviewDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 租户概览只采样有效分配。失败按命名空间汇报，成功行用于合计与明细。
 * 采样在请求线程顺序执行，确保 k8s-server 收到调用方的令牌。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantOverviewService {

    /** 租户概览首屏异常 Pod 名单封顶（spec §8：50；集群页是 200）。 */
    static final int ABNORMAL_POD_CAP = 50;

    private final PlatformTenantNamespaceMapper allocationMapper;
    private final PermissionRegistry permissions;
    private final NamespaceStatService statService;
    private final NamespaceProtectionProperties protection;

    /**
     * 首屏快照：合计 / 逐集群小计 / 两个名单 / 配额三档，全部由本页拿到的切片现算。
     */
    public TenantOverviewDTO overview(String tenantId) {
        List<TenantClusterSummaryDTO> clusters = new ArrayList<>();
        List<NamespaceStatEntry> rows = new ArrayList<>();
        for (Map.Entry<String, List<PlatformTenantNamespace>> e : groupedAllocations(tenantId).entrySet()) {
            TenantClusterSummaryDTO c = new TenantClusterSummaryDTO();
            c.setClusterId(e.getKey());
            c.setClusterName(e.getValue().getFirst().getClusterName());
            c.setNamespaceCount(e.getValue().size());
            NamespaceStatService.Batch batch = statService.rowsForAllocations(tenantId, e.getKey(), e.getValue());
            c.setNamespaceErrors(batch.errors());
            // 至少一个空间采样成功就将集群标为可用。汇总只计成功的快照，失败的空间单独列出。
            c.setAvailable(!batch.rows().isEmpty());
            if (c.isAvailable()) {
                c.setTotal(NamespaceStatMerge.total(batch.rows()));
            }
            addRows(rows, e.getKey(), batch);
            clusters.add(c);
        }
        List<NamespaceSnapshotDTO> all = rows.stream().map(NamespaceStatEntry::getSnapshot).toList();
        List<String> unavailable =
                clusters.stream().filter(c -> !c.isAvailable()).map(TenantClusterSummaryDTO::getClusterId).toList();
        TenantOverviewDTO overview = assemble(tenantId, all, clusters, unavailable);
        // 仅在两个端点权限完全相同时合并返回，避免首屏两次冷采样。自定义明细权限仍由独立端点核验。
        Optional<Set<String>> codes = permissions.requiredCodes(PlatformServices.API, "POST", "/tenant/overview");
        if (codes.isPresent() && codes.equals(permissions.requiredCodes(PlatformServices.API, "POST", "/tenant/overview/breakdown"))) {
            overview.setBreakdown(rows);
        }
        return overview;
    }

    /** 独立的资源明细接口，供旧版页面和单独授权的明细使用。 */
    public List<NamespaceStatEntry> breakdown(String tenantId) {
        List<NamespaceStatEntry> out = new ArrayList<>();
        groupedAllocations(tenantId).forEach((cluster, allocations) ->
                addRows(out, cluster, statService.rowsForAllocations(tenantId, cluster, allocations)));
        return out;
    }

    private static void addRows(List<NamespaceStatEntry> out, String clusterId, NamespaceStatService.Batch batch) {
        if (!batch.errors().isEmpty()) {
            log.warn("租户概览集群 {} 有 {} 个命名空间未计入统计，首个原因为 {}",
                    clusterId, batch.errors().size(), batch.errors().entrySet().iterator().next());
        }
        for (NamespaceSnapshotDTO snapshot : batch.rows()) {
            out.add(new NamespaceStatEntry(clusterId, snapshot, QuotaClassifier.state(snapshot.getStat())));
        }
    }

    private Map<String, List<PlatformTenantNamespace>> groupedAllocations(String tenantId) {
        List<PlatformTenantNamespace> allocations = allocationMapper.listActiveByTenant(tenantId);
        if (allocations == null || allocations.isEmpty()) {
            return Map.of();
        }
        return allocations.stream().collect(Collectors.groupingBy(PlatformTenantNamespace::getClusterId,
                TreeMap::new, Collectors.toList()));
    }

    /** 范围：分配表 → (clusterId → [namespace])；集群按 id 定序，同一请求内的多次调用顺序一致。
     *  <p>public：曲线（{@code TenantOverviewController}）也要拿租户的 ns 集合，从这里取 ——
     *  与快照/明细同源，别在别处再查一次分配表。 */
    public Map<String, List<String>> allocationsByCluster(String tenantId) {
        Map<String, List<String>> result = new TreeMap<>();
        groupedAllocations(tenantId).forEach((id, rows) ->
                result.put(id, rows.stream().map(PlatformTenantNamespace::getNamespace).toList()));
        return result;
    }

    /**
     * 按租户可见范围汇总概览数据。
     *
     * @param tenantId 租户标识
     */
    private TenantOverviewDTO assemble(String tenantId, List<NamespaceSnapshotDTO> all,
                                       List<TenantClusterSummaryDTO> clusters, List<String> unavailable) {
        TenantOverviewDTO out = new TenantOverviewDTO();
        out.setTenantId(tenantId);
        out.setSampledAt(oldest(all));
        out.setTotal(NamespaceStatMerge.total(all));
        out.setClusters(clusters);
        out.setUnavailableClusters(unavailable);
        out.setAbnormalPodTotal(NamespaceStatMerge.abnormalTotal(all));
        out.setAbnormalPodReasonCounts(NamespaceStatMerge.abnormalReasonCounts(all));
        out.setAbnormalPods(NamespaceStatMerge.abnormalPods(all, ABNORMAL_POD_CAP));
        out.setUnhealthyWorkloadTotal(NamespaceStatMerge.unhealthyTotal(all));
        out.setUnhealthyWorkloads(NamespaceStatMerge.unhealthyWorkloads(all, NamespaceStatMerge.UNHEALTHY_WORKLOAD_CAP));

        List<String> withoutQuota = new ArrayList<>();
        List<String> partialQuota = new ArrayList<>();
        boolean requestsQuotaCoverageIncomplete = clusters.stream().anyMatch(c -> !c.getNamespaceErrors().isEmpty());
        BigDecimal cpuHard = null;
        BigDecimal memHard = null;
        BigDecimal cpuUsed = null;
        BigDecimal memUsed = null;
        BigDecimal limCpuHard = null;
        BigDecimal limMemHard = null;
        BigDecimal limCpuUsed = null;
        BigDecimal limMemUsed = null;
        for (NamespaceSnapshotDTO s : all) {
            NamespaceStatDTO st = s.getStat();
            if (st == null) {
                continue;
            }
            String namespace = st.getNamespace();
            if (namespace != null) {
                QuotaState state = QuotaClassifier.state(st);
                // 受保护空间缺少配额时也会影响覆盖完整性，但不列入缺少配额的空间名单。
                requestsQuotaCoverageIncomplete |= state != QuotaState.OK;
                if (state == QuotaState.MISSING && !protection.isProtected(namespace)) {
                    withoutQuota.add(namespace);
                } else if (state == QuotaState.PARTIAL) {
                    partialQuota.add(namespace);
                }
            }
            cpuHard = add(cpuHard, st.getQuotaCpuHard());
            memHard = add(memHard, st.getQuotaMemHard());
            cpuUsed = add(cpuUsed, st.getQuotaCpuUsed());
            memUsed = add(memUsed, st.getQuotaMemUsed());
            limCpuHard = add(limCpuHard, st.getQuotaLimitCpuHard());
            limMemHard = add(limMemHard, st.getQuotaLimitMemHard());
            limCpuUsed = add(limCpuUsed, st.getQuotaLimitCpuUsed());
            limMemUsed = add(limMemUsed, st.getQuotaLimitMemUsed());
        }
        out.setQuotaCpuHard(cpuHard);
        out.setQuotaMemHard(memHard);
        out.setQuotaCpuUsed(cpuUsed);
        out.setQuotaMemUsed(memUsed);
        out.setQuotaLimitCpuHard(limCpuHard);
        out.setQuotaLimitMemHard(limMemHard);
        out.setQuotaLimitCpuUsed(limCpuUsed);
        out.setQuotaLimitMemUsed(limMemUsed);
        out.setNamespacesWithoutQuota(withoutQuota);
        out.setNamespacesPartialQuota(partialQuota);
        out.setRequestsQuotaCoverageIncomplete(requestsQuotaCoverageIncomplete);
        return out;
    }

    /** 本页最旧的一条采样时刻（spec §6.3「数据截至」）；无行 → 0。 */
    private static long oldest(List<NamespaceSnapshotDTO> all) {
        return all.stream().mapToLong(NamespaceSnapshotDTO::getSampledAt).min().orElse(0L);
    }

    private static BigDecimal add(BigDecimal acc, BigDecimal v) {
        if (v == null) {
            return acc;
        }
        return acc == null ? v : acc.add(v);
    }
}
