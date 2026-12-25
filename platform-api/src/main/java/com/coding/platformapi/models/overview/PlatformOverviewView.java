package com.coding.platformapi.models.overview;

import com.coding.platformapi.services.overview.PlatformHealthProbe.ServiceHealth;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 平台总览（{@code POST /overview/platform}）：按资源类型汇总全部<b>可用</b>集群，不按集群拆。
 * <p>null 语义：{@code capacity} = 没有任何可用集群；{@code quota} = 没有任何 ns 配了 hard。前端显示「—」/「未配置」。
 * <p>{@code byNamespace}：Pod、工作负载和中间件的命名空间计数，供资源卡定位；没有可用集群 → null。
 */
public record PlatformOverviewView(
        ServiceHealth services,
        Clusters clusters,
        AlertBreakdown alertsFiring,
        CountBreakdown applications,
        CountBreakdown middleware,
        Workloads workloads,
        Pods pods,
        Tenants tenants,
        Capacity capacity,
        Nodes nodes,
        List<NodeIssue> nodeIssues,
        Namespaces namespaces,
        Quota quota,
        List<NamespaceCounts> byNamespace) {

    /** 已连接 / 不可用以聚合快照是否取得为准（不是 k8s_cluster.status 字段）。 */
    public record Clusters(int connected, int unavailable, List<String> unavailableNames, List<String> unavailableIds,
                           Map<String, String> serverVersions) {
    }

    /** total = Deployment + StatefulSet + DaemonSet。 */
    public record Workloads(long total, long unhealthy) {
    }

    /** abnormal = total − running − pending − succeeded。 */
    public record Pods(long total, long running, long pending, long succeeded, long abnormal) {
    }

    /** 租户启停状态和成员统计。 */
    public record Tenants(long total, long enabled, long disabled, long members, long allocatedNamespaces) {
    }

    /** requests ÷ allocatable 的分子分母（核 / 字节）；limits 合计与可分配比 = 超卖倍数。 */
    public record Capacity(BigDecimal cpuRequest, BigDecimal cpuAllocatable, BigDecimal memRequest, BigDecimal memAllocatable,
                           BigDecimal cpuLimit, BigDecimal memLimit) {
    }

    /** 按就绪状态汇总的节点数量。 */
    public record Nodes(long ready, long notReady) {
    }

    /** 可用集群中 NotReady 节点的分布，只返回有异常节点的集群。 */
    public record NodeIssue(String clusterId, String clusterName, long notReady) {}

    /** 按分配状态和系统用途汇总的命名空间数量。 */
    public record Namespaces(long allocated, long unallocated, long system) {
    }

    /** 一个（集群, 命名空间）的计数；口径同 {@link Pods}（abnormal = podCount − running − pending − succeeded）。 */
    public record NamespaceCounts(String clusterId, String clusterName, String namespace,
                                  long running, long pending, long succeeded, long abnormal, long workloads, long unhealthyWorkloads,
                                  long middlewareNormal, long middlewareAbnormal, long middlewareProcessing) {
    }

    /** 只算配了 hard 的 ns（CPU 与内存各自独立判断）。 */
    public record Quota(BigDecimal cpuUsed, BigDecimal cpuHard, BigDecimal memUsed, BigDecimal memHard) {
    }
}
