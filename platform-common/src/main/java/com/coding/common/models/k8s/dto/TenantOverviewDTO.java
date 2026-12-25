package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 租户概览首屏（`POST /tenant/overview`）。
 * <p>范围取自分配表（平台侧独有），事实取自各命名空间切片（缓存优先），合并只在
 * {@code TenantOverviewService} 一处做一次 —— 于是本 DTO 里的合计恒等于明细逐行相加（spec §6.1）。
 * <p>逐集群降级：某个集群取不到数时，它的行不进合计，但集群 id 出现在 {@link #unavailableClusters}，
 * 该集群的 {@link TenantClusterSummaryDTO#isAvailable()} 为 false —— 首屏显式提示，不整页失败。
 */
@Schema(description = "租户的资源使用、配额与命名空间概览")
@Data
public class TenantOverviewDTO {

    @Schema(description = "租户标识")
    private String tenantId;

    /** 本页各行（= 各命名空间切片）中**最旧**的采样时刻，epoch 毫秒；无数据 → 0（前端显示「数据截至」）。 */
    @Schema(description = "本页各行（= 各命名空间切片）中最旧的采样时刻，epoch 毫秒；无数据 → 0（前端显示「数据截至」）")
    private long sampledAt;

    /** Σ 各行（= 本页明细逐行相加）——同屏"合计 = Σ明细"恒成立。 */
    @Schema(description = "Σ 各行（= 本页明细逐行相加）")
    private ClusterTotalDTO total;

    /** Σ 有配额的行的 hard（无任何配额行 → null，前端据此不给占用百分比）。 */
    @Schema(description = "Σ 有配额的行的 hard（无任何配额行 → null，前端据此不给占用百分比）")
    private BigDecimal quotaCpuHard;
    @Schema(description = "内存请求配额上限")
    private BigDecimal quotaMemHard;
    /** Σ 有配额的行的 used。 */
    @Schema(description = "Σ 有配额的行的 used")
    private BigDecimal quotaCpuUsed;
    @Schema(description = "已用内存请求配额")
    private BigDecimal quotaMemUsed;

    /** Σ 设了 limits 配额（limits.cpu / limits.memory）的行的 hard / used；都没设 → null。 */
    @Schema(description = "Σ 设了 limits 配额（limits.cpu / limits.memory）的行的 hard / used；都没设 → null")
    private BigDecimal quotaLimitCpuHard;
    @Schema(description = "内存限制配额上限")
    private BigDecimal quotaLimitMemHard;
    @Schema(description = "已用 CPU 限制配额")
    private BigDecimal quotaLimitCpuUsed;
    @Schema(description = "已用内存限制配额")
    private BigDecimal quotaLimitMemUsed;

    /** 未配置 ResourceQuota 且需要提醒的命名空间名，排除受保护命名空间。 */
    @Schema(description = "未配置 ResourceQuota 且需要提醒的命名空间名，排除受保护命名空间")
    private List<String> namespacesWithoutQuota;
    /** 有配额但缺 {@code requests.cpu} / {@code requests.memory} 任一 key 的命名空间名（{@code QuotaState.PARTIAL}）。 */
    @Schema(description = "有配额但缺 requests.cpu / requests.memory 任一 key 的命名空间名（QuotaState.PARTIAL）")
    private List<String> namespacesPartialQuota;
    /** 有命名空间未采样成功，或 requests 配额未覆盖所有命名空间。 */
    @Schema(description = "有命名空间未采样成功，或 requests 配额未覆盖所有命名空间")
    private boolean requestsQuotaCoverageIncomplete;

    /** 异常 Pod 总数（全量，未封顶）。 */
    @Schema(description = "异常 Pod 总数（全量，未封顶）")
    private int abnormalPodTotal;
    /** reason 分组计数（全量求和，严重度降序）。 */
    @Schema(description = "reason 分组计数（全量求和，严重度降序）")
    private Map<String, Integer> abnormalPodReasonCounts;
    /** 异常 Pod 名单（跨集群合并后按 severity 排序 + 封顶 50）。 */
    @Schema(description = "异常 Pod 名单（跨集群合并后按 severity 排序 + 封顶 50）")
    private List<AbnormalPodDTO> abnormalPods;

    /** 不健康工作负载总数（全量，未封顶）。 */
    @Schema(description = "不健康工作负载总数（全量，未封顶）")
    private int unhealthyWorkloadTotal;
    /** 不健康工作负载名单（跨集群合并后排序 + 封顶）。 */
    @Schema(description = "不健康工作负载名单（跨集群合并后排序 + 封顶）")
    private List<UnhealthyWorkloadDTO> unhealthyWorkloads;

    /** 逐集群小计（含不可用的集群，其 {@code available=false}、{@code total=null}）。 */
    @Schema(description = "逐集群小计（含不可用的集群，其 available=false、total=null）")
    private List<TenantClusterSummaryDTO> clusters;

    /** 与首屏合计同批次的明细。明细另设访问权限时为空，改走独立接口。 */
    @Schema(description = "与首屏合计同批次的明细")
    private List<NamespaceStatEntry> breakdown;

    /** 本次没有任何可用快照的集群 id。部分缺数见集群行的 namespaceErrors。 */
    @Schema(description = "本次没有任何可用快照的集群 id")
    private List<String> unavailableClusters;
}
