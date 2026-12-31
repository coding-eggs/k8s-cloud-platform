package com.coding.platformapi.trace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.services.ClusterService;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 链路的租户边界。
 *
 * <p>trace 整体没有命名空间，但**每条 span 有**：{@code resource.cluster.name} 由 gateway 统一盖，
 * {@code resource.k8s.namespace.name} 由 k8sattributes 从 Pod 提取。所以租户可见范围 =
 * 分配表里 (集群, 命名空间, 分配 ID) 的集合：
 * <ul>
 *   <li>列表 / 服务候选：把集合拼进 TraceQL，由 Tempo 服务端过滤；</li>
 *   <li>详情：Tempo 的 trace-by-ID 只按 ID 返回整条 trace、没有 span 级投影，所以拉回后
 *       在平台侧按 span 的 (cluster, namespace, allocationId) 过滤；过滤后为空按「不存在」处理，
 *       不暴露「这条 trace 存在但你看不到」。</li>
 * </ul>
 *
 * <p>平台管理员（base token，{@code forcedTenantId == null}）不加任何条件，看全量。
 * 管理员戴上租户帽时与租户用户同规则（与日志查询一致）。
 */
@Service
public class TraceService {

    private final TempoTraceClient tempo;
    private final PlatformTenantNamespaceMapper allocations;
    private final ClusterService clusters;

    public TraceService(TempoTraceClient tempo, PlatformTenantNamespaceMapper allocations,
                        ClusterService clusters) {
        this.tempo = tempo;
        this.allocations = allocations;
        this.clusters = clusters;
    }

    /** 按集群/服务/时间查 trace 列表。 */
    public List<TraceSummaryDTO> search(TraceSearchRequest req, String forcedTenantId) {
        TraceSearchRequest r = req == null ? new TraceSearchRequest() : req;
        // 令牌租户优先于请求租户，先解析可访问的分配范围再向 Tempo 发起搜索。
        return tempo.search(r, scopes(StringUtils.hasText(forcedTenantId) ? forcedTenantId : r.getTenantId()));
    }

    /**
     * 读取链路查询可选的服务名称。
     *
     * @param clusterName 限定查询的集群名称
     * @param namespace 资源所属的命名空间
     * @param start 查询起点的 Unix 时间戳，单位为秒，缺省时取结束时间前一小时
     * @param end 查询终点的 Unix 时间戳，单位为秒，缺省时取当前时间
     * @param requestedTenantId 请求指定的租户标识，仅在登录身份未限定租户时采用
     * @param forcedTenantId 登录身份限定的租户标识，非空白时优先于请求值
     */
    public List<String> serviceNames(String clusterName, String namespace, Long start, Long end,
                                     String requestedTenantId, String forcedTenantId) {
        String tenant = StringUtils.hasText(forcedTenantId) ? forcedTenantId : requestedTenantId;
        // 将生效租户的分配范围同时用于服务名查询，不能只按集群和命名空间名称筛选。
        return tempo.serviceNames(clusterName, namespace, start, end, scopes(tenant));
    }

    /** 查看一条 trace 的完整调用链（span 列表按开始时间排序）。 */
    public TraceDetailDTO get(String traceId, String forcedTenantId) {
        // 先解析登录租户的可用分配，租户没有可用范围时在查询 Tempo 前拒绝。
        List<TraceScope> scopes = scopes(forcedTenantId);
        TraceDetailDTO detail = tempo.get(traceId);
        if (detail.getSpans() == null || detail.getSpans().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.TRACE_NOT_FOUND);
        }
        if (scopes.isEmpty()) {
            return detail;
        }
        // 逐个核对 span 的集群、命名空间和分配 ID，跨租户链路只保留当前可见的部分。
        List<SpanDTO> visible = detail.getSpans().stream()
                .filter(span -> inScope(scopes, span))
                .toList();
        // 同一条链路可跨多个空间。过滤后没有可见 span 时，沿用链路不存在的错误码。
        if (visible.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.TRACE_NOT_FOUND);
        }
        return new TraceDetailDTO(detail.getTraceId(), visible);
    }

    private static boolean inScope(List<TraceScope> scopes, SpanDTO span) {
        if (span.getClusterName() == null || span.getNamespace() == null) {
            return false; // 缺资源属性的 span（istio/waypoint 等）对租户不可见
        }
        for (TraceScope scope : scopes) {
            if (scope.clusterName().equals(span.getClusterName())
                    && scope.namespace().equals(span.getNamespace())
                    && scope.allocationId().equals(span.getAllocationId())) {
                return true;
            }
        }
        return false;
    }

    /** 空列表 = 平台管理员（不过滤）；租户没有可用分配时直接拒绝（fail closed）。 */
    private List<TraceScope> scopes(String tenantId) {
        if (!StringUtils.hasText(tenantId)) {
            return List.of();
        }
        List<PlatformTenantNamespace> rows = allocations.listActiveByTenant(tenantId);
        if (rows == null || rows.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE,
                    "该租户当前没有可访问的命名空间，无法查询链路");
        }
        Set<TraceScope> out = new LinkedHashSet<>();
        for (PlatformTenantNamespace row : rows) {
            if (!StringUtils.hasText(row.getId()) || !StringUtils.hasText(row.getNamespaceUid())) {
                continue;
            }
            // 仅忽略仍有分配记录的已删除集群。其余查询失败必须在访问 Tempo 前终止。
            TraceScope scope = allocationScope(row);
            if (scope != null) {
                out.add(scope);
            }
        }
        if (out.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE,
                    "该租户当前没有可访问的集群，无法查询链路");
        }
        return new ArrayList<>(out);
    }

    /** 集群已不存在时返回空，查询故障和其他业务错误沿原调用链上抛。 */
    private TraceScope allocationScope(PlatformTenantNamespace row) {
        String clusterName;
        try {
            clusterName = clusters.requireName(row.getClusterId());
        } catch (CloudPlatformException failure) {
            if (EnumResponseType.CLUSTER_NOT_EXIST.getCode().equals(failure.getCode())) {
                return null;
            }
            throw failure;
        }
        return new TraceScope(clusterName, row.getNamespace(), row.getId());
    }
}
