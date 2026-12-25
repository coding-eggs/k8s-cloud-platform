package com.coding.platformapi.models.overview;

import com.coding.platformapi.models.overview.PlatformOverviewView.Namespaces;
import com.coding.platformapi.models.overview.PlatformOverviewView.Nodes;
import com.coding.platformapi.models.overview.PlatformOverviewView.Pods;
import com.coding.platformapi.models.overview.PlatformOverviewView.Quota;
import com.coding.platformapi.models.overview.PlatformOverviewView.Workloads;

/**
 * 某个范围（集群 / 命名空间 / 租户）概览页上新增的计数卡数据。
 * <ul>
 *   <li>四个计数块：调用者没有对应读权限 → <b>null</b>（前端不渲染该卡，而不是显示 0）。</li>
 *   <li>{@code pods / workloads / quota}：仅命名空间范围有值（集群 / 租户页已有自己的概览数据）。</li>
 *   <li>{@code nodes / namespaces}：仅集群范围；{@code namespaceCount / memberCount}：仅租户范围。</li>
 * </ul>
 *
 * @param applications 应用统计
 * @param middleware 中间件统计
 * @param pipelines 流水线统计
 * @param alerts 告警统计
 * @param pods Pod 统计
 * @param workloads 工作负载统计
 * @param quota 资源配额统计
 * @param nodes 节点统计
 * @param namespaces 命名空间统计
 * @param namespaceCount 命名空间数量
 * @param memberCount 成员数量
 */
public record ScopeSummaryView(
        CountBreakdown applications,
        CountBreakdown middleware,
        CountBreakdown pipelines,
        AlertBreakdown alerts,
        Pods pods,
        Workloads workloads,
        Quota quota,
        Nodes nodes,
        Namespaces namespaces,
        Long namespaceCount,
        Long memberCount) {
}
