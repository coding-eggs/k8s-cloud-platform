package com.coding.platformapi.metrics;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.metrics.model.PromResult;
import com.coding.platformapi.services.NamespaceStatService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Objects;

/** 对照命名空间扩容申请与实际用量，分别提供租户和审核视图。 */
@Service
@RequiredArgsConstructor
public class ExpansionUsageService {
    private static final int STEP = 1800;
    private final PlatformTenantNamespaceMapper allocations;
    private final NamespaceRequestMapper requests;
    private final AuthContext auth;
    private final K8sClusterMapper clusters;
    private final NamespaceStatService stats;
    private final ThanosQueryClient thanos;

    /** 扩容申请中用于对比实际资源用量的数据来源。 */
    public enum Part {
        /** 按当前分配记录读取命名空间的用量快照和采样时间。 */
        CURRENT,
        /** 从 Thanos 汇总近七天的用量，仅采用采样窗口落在本次分配期间的数据。 */
        HISTORY
    }

    /**
     * 申请内容与实际资源用量的对照。
     *
     * @param current 当前用量
     * @param sampledAt 当前用量采样时间
     * @param history 历史用量统计
     */
    @Schema(description = "资源扩容申请与当前及历史用量的对照")
    public record Comparison(
            @Schema(description = "当前用量") NamespaceStatDTO current,
            @Schema(description = "当前用量采样时间") Long sampledAt,
            @Schema(description = "历史用量统计") ExpansionUsage.History history) {}

    /**
     * 按租户访问范围对照扩容申请和实际用量。
     *
     * @param allocationId 命名空间分配记录标识
     * @param part 用量统计范围，{@code CURRENT} 查询当前快照，{@code HISTORY} 汇总近七天内本次分配期间的用量
     */
    public Comparison tenant(String allocationId, Part part) {
        String tenant = auth.hatTenantId();
        PlatformTenantNamespace allocation = allocations.selectByPrimaryKey(allocationId);
        if (tenant == null || allocation == null || !tenant.equals(allocation.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ALLOCATION_NOT_EXIST);
        }
        // Shared namespace boundary includes ACTIVE lifecycle and database-clock expiry.
        PlatformTenantNamespace active =
                allocations.selectByTenantClusterNs(tenant, allocation.getClusterId(), allocation.getNamespace());
        if (active == null || !allocationId.equals(active.getId())) {
            throw new CloudPlatformException(EnumResponseType.ALLOCATION_NOT_EXIST, "空间分配已失效");
        }
        return compare(active, part, tenant);
    }

    /** 为审核流程提供扩容前后的用量对照。 */
    public Comparison review(String requestId, Part part) {
        if (!auth.isPlatformSide()) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT, "需要平台管理员权限");
        }
        NamespaceRequest request = requests.findForComparison(requestId);
        if (request == null || !"EXPAND".equals(request.getKind()) || request.getAllocationId() == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "扩容申请不存在");
        }
        // 审批用量按申请中的分配 ID 查询，再核对租户、集群和空间，避免使用同名空间的新分配。
        PlatformTenantNamespace allocation = allocations.selectByPrimaryKey(request.getAllocationId());
        // 以原申请关联的分配记录核对租户、集群和命名空间，不按同名空间推断用量归属。
        if (allocation == null || !Objects.equals(request.getTenantId(), allocation.getTenantId())
                || !Objects.equals(request.getClusterId(), allocation.getClusterId())
                || !Objects.equals(request.getNamespace(), allocation.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ALLOCATION_NOT_EXIST, "原空间分配已失效");
        }
        return compare(allocation, part, null);
    }

    /** 核实分配记录与申请对象后生成用量对照。 */
    private Comparison compare(PlatformTenantNamespace allocation, Part part, String tenant) {
        String clusterId = allocation.getClusterId();
        String namespace = allocation.getNamespace();
        if (part == Part.CURRENT) {
            NamespaceSnapshotDTO snapshot = stats.rowForAllocation(allocation.getId(), tenant, clusterId, namespace);
            return new Comparison(snapshot.getStat(), snapshot.getSampledAt(), null);
        }
        K8sCluster cluster = clusters.selectByPrimaryKey(clusterId);
        if (cluster == null || cluster.getDeletedAt() != null || cluster.getClusterName() == null || cluster.getClusterName().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "集群监控标识不可用");
        }
        long end = Instant.now().getEpochSecond() / STEP * STEP;
        long start = end - Duration.ofDays(7).toSeconds();
        // The rate window and Prometheus lookback must also fall within this allocation's lifetime.
        long eligible = allocation.getCreateTime() == null ? start
                : Math.max(start, allocation.getCreateTime().toInstant().getEpochSecond() + 301);
        // 向上对齐到第一个可用采样点。窗口内没有可用点时直接聚合空样本，不请求 Thanos。
        long from = Math.ceilDiv(eligible, STEP) * STEP;
        if (from > end) {
            return new Comparison(null, null, ExpansionUsage.aggregate(start, end, STEP, List.of()));
        }
        if (clusters.hasOverlappingMetricName(clusterId, cluster.getClusterName(), new Date((from - 300) * 1000))) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "监控窗口内存在同名集群，无法区分用量");
        }
        // 将实际用量、资源请求和控制器关系一起查询，历史对比要求完整响应。
        List<PromResult<ExpansionUsage.Labels>> rows = thanos.queryCompleteRange(ExpansionUsage.query(cluster.getClusterName(), namespace),
                from, end, STEP, ExpansionUsage.Labels.class);
        // 按各采样点的归属汇总，再用原始时间边界区分对比区间。
        return new Comparison(null, null, ExpansionUsage.aggregate(start, end, STEP, rows));
    }
}
