package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 单个命名空间的资源明细行（集群概览「资源明细」tab / per-ns 用量）。
 * <p>口径：cpu=核、memory=字节（{@link BigDecimal} 基础单位）；allocated = {@code cpuRequest/memRequest}。
 * <p>{@code quota*} 来自该命名空间的 ResourceQuota（B3 已落地）：固定取 {@code requests.cpu} /
 * {@code requests.memory} 两个 key —— 与平台配额编辑器的口径同一对 key（见 {@code CoreV1ResourceQuotaConverter}）。
 * 无 ResourceQuota 时为 {@code null}（前端显示「—」），不是 0。
 * 一个 ns 有多份 ResourceQuota 时求和（实测罕见；两份同 key 的 quota 语义上互不叠加，此处取近似）。
 */
@Schema(description = "单个命名空间的资源数量与配额使用统计")
@Data
public class NamespaceStatDTO {

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "Pod 数量")
    private int podCount;
    /** 非异常且 phase=Running 的 Pod 数 */
    @Schema(description = "非异常且 phase=Running 的 Pod 数")
    private int podRunning;
    /** 异常原因恰为「Pending」的 Pod 数（单纯等调度 / 建容器；拉镜像失败等更严重的原因归异常） */
    @Schema(description = "异常原因恰为「Pending」的 Pod 数（单纯等调度 / 建容器；拉镜像失败等更严重的原因归异常）")
    private int podPending;
    /** 非异常且 phase=Succeeded（Job 跑完）的 Pod 数。异常数 = podCount - 三者之和 */
    @Schema(description = "非异常且 phase=Succeeded（Job 跑完）的 Pod 数")
    private int podSucceeded;
    @Schema(description = "Deployment 数量")
    private int deployCount;
    @Schema(description = "StatefulSet 数量")
    private int stsCount;
    @Schema(description = "DaemonSet 数量")
    private int dsCount;
    @Schema(description = "Service 数量")
    private int svcCount;
    @Schema(description = "持久卷声明数量")
    private int pvcCount;

    /** Σ pod requests.cpu（核） */
    @Schema(description = "Σ pod requests.cpu（核）")
    private BigDecimal cpuRequest;
    /** Σ pod requests.memory（字节） */
    @Schema(description = "Σ pod requests.memory（字节）")
    private BigDecimal memRequest;
    /** Σ pod limits.cpu（核） */
    @Schema(description = "Σ pod limits.cpu（核）")
    private BigDecimal cpuLimit;
    /** Σ pod limits.memory（字节） */
    @Schema(description = "Σ pod limits.memory（字节）")
    private BigDecimal memLimit;

    /** ResourceQuota status.hard["requests.cpu"]（核）；无 quota → null */
    @Schema(description = "ResourceQuota status.hard[\"requests.cpu\"]（核）；无 quota → null")
    private BigDecimal quotaCpuHard;
    /** ResourceQuota status.hard["requests.memory"]（字节）；无 quota → null */
    @Schema(description = "ResourceQuota status.hard[\"requests.memory\"]（字节）；无 quota → null")
    private BigDecimal quotaMemHard;
    /** ResourceQuota status.used["requests.cpu"]（核）；无 quota → null */
    @Schema(description = "ResourceQuota status.used[\"requests.cpu\"]（核）；无 quota → null")
    private BigDecimal quotaCpuUsed;
    /** ResourceQuota status.used["requests.memory"]（字节）；无 quota → null */
    @Schema(description = "ResourceQuota status.used[\"requests.memory\"]（字节）；无 quota → null")
    private BigDecimal quotaMemUsed;

    /** ResourceQuota spec.hard["limits.cpu"]（核）—— 约束「limits 之和」，与 requests 配额是两条线；未设 → null */
    @Schema(description = "ResourceQuota spec.hard[\"limits.cpu\"]（核）")
    private BigDecimal quotaLimitCpuHard;
    /** ResourceQuota spec.hard["limits.memory"]（字节）；未设 → null */
    @Schema(description = "ResourceQuota spec.hard[\"limits.memory\"]（字节）；未设 → null")
    private BigDecimal quotaLimitMemHard;
    /** ResourceQuota status.used["limits.cpu"]（核）；未设 → null */
    @Schema(description = "ResourceQuota status.used[\"limits.cpu\"]（核）；未设 → null")
    private BigDecimal quotaLimitCpuUsed;
    /** ResourceQuota status.used["limits.memory"]（字节）；未设 → null */
    @Schema(description = "ResourceQuota status.used[\"limits.memory\"]（字节）；未设 → null")
    private BigDecimal quotaLimitMemUsed;
    @Schema(description = "Pod 数量配额上限")
    private BigDecimal quotaPodsHard;
    @Schema(description = "已使用的 Pod 数量配额")
    private BigDecimal quotaPodsUsed;
    @Schema(description = "持久卷声明数量配额上限")
    private BigDecimal quotaPvcHard;
    @Schema(description = "已使用的持久卷声明数量配额")
    private BigDecimal quotaPvcUsed;
}
