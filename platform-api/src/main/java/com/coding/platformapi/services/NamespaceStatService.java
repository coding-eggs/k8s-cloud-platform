package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sNamespaceStatClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 命名空间切片的**唯一读写入口**：缓存优先、未命中采样、必要时补采。
 * <p>三个消费者共用它（租户概览 / 集群概览明细 / 命名空间详情页），所以口径与新鲜度规则只需要在这里成立一次。
 * <p><b>页内一致性阈值</b>：调用方要一次拿到多行时（"多行拼一个数"），若各行 sampledAt 相差超过
 * {@link #SKEW_TOLERANCE_MILLIS}，把**过旧的那些**在本次请求内重采 —— 否则页面上的"合计"会是
 * 几个不同时刻的行硬加出来的数（那个数在任何瞬间都不曾存在）。补完即自愈：后续 15s 内的读取不再触发。
 * 单行消费者（命名空间页）不走这条：它本来就只一行，没有"页内"可言。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NamespaceStatService {

    static final Duration TTL = Duration.ofSeconds(45);
    static final long SKEW_TOLERANCE_MILLIS = 15_000L;
    private static final TypeReference<NamespaceSnapshotDTO> TYPE = new TypeReference<>() {};

    private final RedisJsonCache cache;
    private final K8sNamespaceStatClient client;
    private final AuthContext auth;

    private String key(String tenantId, String clusterId, String namespace) {
        String prefix = tenantId == null ? "ns:" : "ns-" + view(tenantId) + ":";
        return prefix + clusterId + ":" + namespace;
    }

    /** 平台代管也是显式传 tenantId，但向集群提交请求的身份与租户 SA 不同。 */
    private String view(String tenantId) {
        if (tenantId == null) {
            return "platform";
        }
        boolean delegated = auth.hatTenantId() == null && auth.isPlatformSide();
        return (delegated ? "delegate:" : "tenant:") + tenantId;
    }

    /**
     * 汇总单个命名空间的统计信息。
     *
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public NamespaceSnapshotDTO row(String tenantId, String clusterId, String namespace) {
        return cache.get(key(tenantId, clusterId, namespace), TTL, TYPE, () -> sample(tenantId, clusterId, namespace));
    }

    /** 扩容审批按分配记录采样，不能复用重新分配前同名空间的缓存。 */
    public NamespaceSnapshotDTO rowForAllocation(String allocationId, String tenantId, String clusterId, String namespace) {
        return cache.get("ns-allocation:" + view(tenantId) + ":" + allocationId,
                TTL, TYPE, () -> sample(tenantId, clusterId, namespace));
    }

    /**
     * 批量汇总命名空间的统计信息。
     *
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     */
    public List<NamespaceSnapshotDTO> rows(String tenantId, String clusterId, Collection<String> namespaces) {
        if (namespaces == null || namespaces.isEmpty()) {
            return List.of();
        }
        Map<String, String> keys = new TreeMap<>();
        namespaces.forEach(ns -> keys.put(ns, key(tenantId, clusterId, ns)));
        return collect(tenantId, clusterId, keys, null);
    }

    /**
     * 批量统计得到的明细和查询错误。
     *
     * @param rows 批量处理的记录
     * @param errors 错误明细
     */
    record Batch(List<NamespaceSnapshotDTO> rows, Map<String, String> errors) {}

    /** 只复用同一视图、分配记录及角色模板下读取的快照。批量命中仍只需一次 MGET。 */
    Batch rowsForAllocations(String tenantId, String clusterId, List<PlatformTenantNamespace> allocations) {
        String prefix = "ns-overview:" + view(tenantId) + ":" + clusterId + ":";
        Map<String, String> keys = new TreeMap<>();
        for (PlatformTenantNamespace allocation : allocations) {
            keys.put(allocation.getNamespace(), prefix + allocation.getId() + ":" + allocation.getRoleTemplateId());
        }
        Map<String, String> errors = new LinkedHashMap<>();
        return new Batch(collect(tenantId, clusterId, keys, errors), errors);
    }

    /** 仅租户概览能显式报告缺数。其他消费者遇到错误继续抛出，避免静默少算。 */
    private List<NamespaceSnapshotDTO> collect(String tenantId, String clusterId, Map<String, String> keys,
                                               Map<String, String> errors) {
        Map<String, NamespaceSnapshotDTO> hits = cache.getMany(keys.values(), TYPE);
        // 以本批缓存中最新的采样时间为基准。即使缓存仍命中，落后超过容差的空间也要重新采样。
        long newest = hits.values().stream().mapToLong(NamespaceSnapshotDTO::getSampledAt).max().orElse(0L);
        Map<String, NamespaceSnapshotDTO> toWrite = new LinkedHashMap<>();
        List<NamespaceSnapshotDTO> out = new ArrayList<>();
        String clusterError = null;
        for (Map.Entry<String, String> entry : keys.entrySet()) {
            String ns = entry.getKey();
            NamespaceSnapshotDTO s = hits.get(entry.getValue());
            if (s == null || newest - s.getSampledAt() > SKEW_TOLERANCE_MILLIS) {
                // 已确认连接故障后不再逐个等待超时，仍保留其他未过期的缓存行。
                if (clusterError != null) {
                    errors.put(ns, clusterError);
                    continue;
                }
                try {
                    s = sample(tenantId, clusterId, ns);
                } catch (RuntimeException ex) {
                    if (errors == null) {
                        throw ex;
                    }
                    Issue issue = samplingIssue(ex);
                    errors.put(ns, issue.reason());
                    if (issue.clusterWide()) {
                        clusterError = issue.reason();
                    }
                    continue;
                }
                if (s != null) {
                    toWrite.put(entry.getValue(), s);
                }
            }
            if (errors != null && (s == null || s.getStat() == null || !ns.equals(s.getStat().getNamespace()))) {
                errors.put(ns, "未取得有效的命名空间快照");
                toWrite.remove(entry.getValue());
                continue;
            }
            out.add(s);
        }
        cache.setMany(toWrite, TTL);
        return out;
    }

    /**
     * 失败原因及其是否影响整个集群。
     *
     * @param reason 问题原因
     * @param clusterWide 是否影响整个集群
     */
    private record Issue(String reason, boolean clusterWide) {}

    /** 上游原文可能包含集群地址、服务账号或请求参数，只向前端返回固定描述。 */
    private static Issue samplingIssue(RuntimeException ex) {
        Integer code = ex instanceof CloudPlatformException c ? c.getCode() : null;
        String message = String.valueOf(ex.getMessage()).toLowerCase(Locale.ROOT);
        if (EnumResponseType.K8S_RBAC_FORBIDDEN.getCode().equals(code)) {
            return new Issue(message.contains("resourcequotas")
                    ? "缺少读取资源配额的权限，请联系管理员检查 RBAC 模板"
                    : "缺少读取命名空间资源的权限，请联系管理员检查 RBAC 模板", false);
        }
        if (EnumResponseType.NAMESPACE_NOT_ACCESSIBLE.getCode().equals(code)
                || EnumResponseType.TENANT_MISMATCH.getCode().equals(code)) {
            return new Issue("无法访问命名空间，请联系管理员核对分配记录", false);
        }
        if (EnumResponseType.CLUSTER_DISABLED.getCode().equals(code)) {
            return new Issue("集群已停用", true);
        }
        if (message.contains("timeout") || message.contains("timed out") || message.contains("超时")) {
            return new Issue("读取集群资源超时，请稍后重试", true);
        }
        // 将集群与执行面连接失败统一归为访问问题，避免解释成没有资源。
        if (EnumResponseType.K8S_CONNECT_FAILED.getCode().equals(code)
                || EnumResponseType.CLUSTER_NOT_EXIST.getCode().equals(code)
                || message.startsWith("调用 k8s-server 失败") || message.contains("connection refused")) {
            return new Issue("无法连接集群或资源服务，请稍后重试", true);
        }
        return new Issue("读取命名空间资源失败，请稍后重试", false);
    }

    /** tenantId 为空走平台入口。租户视图与平台代管走按命名空间核验归属的入口。 */
    private NamespaceSnapshotDTO sample(String tenantId, String clusterId, String namespace) {
        return tenantId == null
                ? client.platformRow(clusterId, namespace)
                : client.row(tenantId, clusterId, namespace);
    }

    /**
     * 一次采样填 N 个键（同一个 {@code sampledAt}）—— 由集群那次聚合的切片来，
     * 平台概览与平台命名空间页复用，租户概览单独采样。
     * <p><b>ns 键的拼法只在这里出现一次</b>：调用方（{@code ClusterService}）只管给切片，
     * 键由本方法拼 —— 不许在别处再写一遍 {@code "ns:" + clusterId + ":" + ns}。
     */
    public void putClusterSlices(String clusterId, List<NamespaceSnapshotDTO> slices) {
        if (slices == null || slices.isEmpty()) {
            return;
        }
        Map<String, NamespaceSnapshotDTO> values = new LinkedHashMap<>();
        slices.forEach(s -> values.put(key(null, clusterId, s.getStat().getNamespace()), s));
        cache.setMany(values, TTL);
    }
}
