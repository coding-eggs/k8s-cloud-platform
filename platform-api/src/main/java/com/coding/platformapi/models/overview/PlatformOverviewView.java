package com.coding.platformapi.models.overview;

import com.coding.platformapi.services.overview.PlatformHealthProbe.ServiceHealth;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 平台总览（{@code POST /overview/platform}）：按资源类型汇总全部<b>可用</b>集群，不按集群拆。
 * <p>null 语义：{@code capacity} = 没有任何可用集群；{@code quota} = 没有任何 ns 配了 hard。前端显示「—」/「未配置」。
 * <p>{@code byNamespace}：Pod、工作负载和中间件的命名空间计数，供资源卡定位；没有可用集群 → null。
 *
 * @param services 平台服务健康情况
 * @param clusters 集群连接情况
 * @param alertsFiring 触发中的告警统计
 * @param applications 应用统计
 * @param middleware 中间件统计
 * @param workloads 工作负载统计
 * @param pods Pod 统计
 * @param tenants 租户统计
 * @param capacity 资源容量统计
 * @param nodes 节点就绪统计
 * @param nodeIssues 各集群的异常节点分布
 * @param namespaces 命名空间统计
 * @param quota 资源配额统计
 * @param byNamespace 分命名空间统计明细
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

    /**
     * 已连接 / 不可用以聚合快照是否取得为准（不是 k8s_cluster.status 字段）。
     *
     * @param connected 已连接集群数
     * @param unavailable 不可用集群数
     * @param unavailableNames 不可用集群名称
     * @param unavailableIds 不可用集群标识
     * @param serverVersions 集群服务端版本信息
     */
    public record Clusters(int connected, int unavailable, List<String> unavailableNames, List<String> unavailableIds,
                           Map<String, String> serverVersions) {
    }

    /**
     * total = Deployment + StatefulSet + DaemonSet。
     *
     * @param total 工作负载总数
     * @param unhealthy 异常工作负载数
     */
    public record Workloads(long total, long unhealthy) {
    }

    /**
     * abnormal = total − running − pending − succeeded。
     *
     * @param total Pod 总数
     * @param running 运行中的数量
     * @param pending 等待中的数量
     * @param succeeded 已成功结束的数量
     * @param abnormal 异常数量
     */
    public record Pods(long total, long running, long pending, long succeeded, long abnormal) {
    }

    /**
     * 租户启停状态和成员统计。
     *
     * @param total 租户总数
     * @param enabled 启用的租户数
     * @param disabled 停用的租户数
     * @param members 成员数
     * @param allocatedNamespaces 已分配的命名空间数
     */
    public record Tenants(long total, long enabled, long disabled, long members, long allocatedNamespaces) {
    }

    /**
     * requests ÷ allocatable 的分子分母（核 / 字节）；limits 合计与可分配比 = 超卖倍数。
     *
     * @param cpuRequest CPU 请求总量
     * @param cpuAllocatable 可分配 CPU 总量
     * @param memRequest 内存请求总量
     * @param memAllocatable 可分配内存总量
     * @param cpuLimit CPU 限制总量
     * @param memLimit 内存限制总量
     */
    public record Capacity(BigDecimal cpuRequest, BigDecimal cpuAllocatable, BigDecimal memRequest, BigDecimal memAllocatable,
                           BigDecimal cpuLimit, BigDecimal memLimit) {
    }

    /**
     * 按就绪状态汇总的节点数量。
     *
     * @param ready 就绪节点数
     * @param notReady 未就绪节点数
     */
    public record Nodes(long ready, long notReady) {
    }

    /**
     * 可用集群中 NotReady 节点的分布，只返回有异常节点的集群。
     *
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     * @param notReady 集群中未就绪的节点数
     */
    public record NodeIssue(String clusterId, String clusterName, long notReady) {}

    /**
     * 按分配状态和系统用途汇总的命名空间数量。
     *
     * @param allocated 已分配的命名空间数
     * @param unallocated 未分配的命名空间数
     * @param system 系统命名空间数
     */
    public record Namespaces(long allocated, long unallocated, long system) {
    }

    /**
     * 一个（集群, 命名空间）的计数；口径同 {@link Pods}（abnormal = podCount − running − pending − succeeded）。
     *
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     * @param namespace 命名空间名称
     * @param running 运行中的 Pod 数
     * @param pending 等待中的 Pod 数
     * @param succeeded 成功结束的 Pod 数
     * @param abnormal 异常 Pod 数
     * @param workloads 工作负载总数
     * @param unhealthyWorkloads 异常工作负载数
     * @param middlewareNormal 正常中间件数
     * @param middlewareAbnormal 异常中间件数
     * @param middlewareProcessing 处理中间件数
     */
    public record NamespaceCounts(String clusterId, String clusterName, String namespace,
                                  long running, long pending, long succeeded, long abnormal, long workloads, long unhealthyWorkloads,
                                  long middlewareNormal, long middlewareAbnormal, long middlewareProcessing) {
    }

    /**
     * 只算配了 hard 的 ns（CPU 与内存各自独立判断）。
     *
     * @param cpuUsed 已使用的 CPU 配额
     * @param cpuHard CPU 配额上限
     * @param memUsed 已使用的内存配额
     * @param memHard 内存配额上限
     */
    public record Quota(BigDecimal cpuUsed, BigDecimal cpuHard, BigDecimal memUsed, BigDecimal memHard) {
    }
}
