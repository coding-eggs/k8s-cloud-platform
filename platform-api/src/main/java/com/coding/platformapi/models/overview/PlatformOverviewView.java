package com.coding.platformapi.models.overview;

import io.swagger.v3.oas.annotations.media.Schema;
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
 * @param alertsFiring 触发中的告警统计，无可用集群或告警查询失败时为空
 * @param applications 应用统计，无可用集群或应用查询失败时为空
 * @param middleware 仅汇总状态完整的集群，无可统计集群时为空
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
@Schema(description = "平台服务、集群、应用与资源使用概览")
public record PlatformOverviewView(
        @Schema(description = "平台服务健康情况") ServiceHealth services,
        @Schema(description = "集群连接情况") Clusters clusters,
        @Schema(description = "触发中的告警统计，无可用集群或告警查询失败时为空") AlertBreakdown alertsFiring,
        @Schema(description = "应用统计，无可用集群或应用查询失败时为空") CountBreakdown applications,
        @Schema(description = "状态完整的集群中间件统计，无可统计集群时为空") CountBreakdown middleware,
        @Schema(description = "工作负载统计") Workloads workloads,
        @Schema(description = "Pod 统计") Pods pods,
        @Schema(description = "租户统计") Tenants tenants,
        @Schema(description = "资源容量统计") Capacity capacity,
        @Schema(description = "节点就绪统计") Nodes nodes,
        @Schema(description = "各集群的异常节点分布") List<NodeIssue> nodeIssues,
        @Schema(description = "命名空间统计") Namespaces namespaces,
        @Schema(description = "资源配额统计") Quota quota,
        @Schema(description = "分命名空间统计明细") List<NamespaceCounts> byNamespace) {

    /**
     * 已连接要求集群快照和命名空间统计完整。中间件状态缺失仅影响中间件统计。
     *
     * @param connected 已连接集群数
     * @param unavailable 不可用集群数
     * @param unavailableNames 不可用集群名称
     * @param unavailableIds 不可用集群标识
     * @param serverVersions 集群服务端版本信息
     * @param middlewareUnavailableNames 已连接但未计入中间件总数和明细的集群名称
     */
    @Schema(description = "集群连接情况、不可用集群与服务端版本")
    public record Clusters(
            @Schema(description = "已连接集群数") int connected,
            @Schema(description = "不可用集群数") int unavailable,
            @Schema(description = "不可用集群名称") List<String> unavailableNames,
            @Schema(description = "不可用集群标识") List<String> unavailableIds,
            @Schema(description = "集群服务端版本信息") Map<String, String> serverVersions,
            @Schema(description = "已连接但中间件状态不完整、未计入中间件总数和明细的集群名称")
            List<String> middlewareUnavailableNames) {
    }

    /**
     * total = Deployment + StatefulSet + DaemonSet。
     *
     * @param total 工作负载总数
     * @param unhealthy 异常工作负载数
     */
    @Schema(description = "工作负载总数与异常数量")
    public record Workloads(
            @Schema(description = "工作负载总数") long total,
            @Schema(description = "异常工作负载数") long unhealthy) {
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
    @Schema(description = "Pod 总数与运行阶段分布")
    public record Pods(
            @Schema(description = "Pod 总数") long total,
            @Schema(description = "运行中的数量") long running,
            @Schema(description = "等待中的数量") long pending,
            @Schema(description = "已成功结束的数量") long succeeded,
            @Schema(description = "异常数量") long abnormal) {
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
    @Schema(description = "租户启停状态、成员和命名空间分配统计")
    public record Tenants(
            @Schema(description = "租户总数") long total,
            @Schema(description = "启用的租户数") long enabled,
            @Schema(description = "停用的租户数") long disabled,
            @Schema(description = "成员数") long members,
            @Schema(description = "已分配的命名空间数") long allocatedNamespaces) {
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
    @Schema(description = "CPU 和内存的请求量、限制量与可分配量")
    public record Capacity(
            @Schema(description = "CPU 请求总量") BigDecimal cpuRequest,
            @Schema(description = "可分配 CPU 总量") BigDecimal cpuAllocatable,
            @Schema(description = "内存请求总量") BigDecimal memRequest,
            @Schema(description = "可分配内存总量") BigDecimal memAllocatable,
            @Schema(description = "CPU 限制总量") BigDecimal cpuLimit,
            @Schema(description = "内存限制总量") BigDecimal memLimit) {
    }

    /**
     * 按就绪状态汇总的节点数量。
     *
     * @param ready 就绪节点数
     * @param notReady 未就绪节点数
     */
    @Schema(description = "按就绪状态汇总的节点数量")
    public record Nodes(
            @Schema(description = "就绪节点数") long ready,
            @Schema(description = "未就绪节点数") long notReady) {
    }

    /**
     * 可用集群中 NotReady 节点的分布，只返回有异常节点的集群。
     *
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     * @param notReady 集群中未就绪的节点数
     */
    @Schema(description = "单个集群的未就绪节点数量")
    public record NodeIssue(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "集群名称") String clusterName,
            @Schema(description = "集群中未就绪的节点数") long notReady) {}

    /**
     * 按分配状态和系统用途汇总的命名空间数量。
     *
     * @param allocated 已分配的命名空间数
     * @param unallocated 未分配的命名空间数
     * @param system 系统命名空间数
     */
    @Schema(description = "按分配状态及系统用途汇总的命名空间数量")
    public record Namespaces(
            @Schema(description = "已分配的命名空间数") long allocated,
            @Schema(description = "未分配的命名空间数") long unallocated,
            @Schema(description = "系统命名空间数") long system) {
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
    @Schema(description = "单个命名空间的 Pod、工作负载与中间件数量分布")
    public record NamespaceCounts(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "集群名称") String clusterName,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "运行中的 Pod 数") long running,
            @Schema(description = "等待中的 Pod 数") long pending,
            @Schema(description = "成功结束的 Pod 数") long succeeded,
            @Schema(description = "异常 Pod 数") long abnormal,
            @Schema(description = "工作负载总数") long workloads,
            @Schema(description = "异常工作负载数") long unhealthyWorkloads,
            @Schema(description = "正常中间件数") long middlewareNormal,
            @Schema(description = "异常中间件数") long middlewareAbnormal,
            @Schema(description = "处理中间件数") long middlewareProcessing) {
    }

    /**
     * 只算配了 hard 的 ns（CPU 与内存各自独立判断）。
     *
     * @param cpuUsed 已使用的 CPU 配额
     * @param cpuHard CPU 配额上限
     * @param memUsed 已使用的内存配额
     * @param memHard 内存配额上限
     */
    @Schema(name = "PlatformOverviewQuota", description = "已配置 CPU 或内存配额的命名空间用量与上限汇总")
    public record Quota(
            @Schema(description = "已使用的 CPU 配额") BigDecimal cpuUsed,
            @Schema(description = "CPU 配额上限") BigDecimal cpuHard,
            @Schema(description = "已使用的内存配额") BigDecimal memUsed,
            @Schema(description = "内存配额上限") BigDecimal memHard) {
    }
}
