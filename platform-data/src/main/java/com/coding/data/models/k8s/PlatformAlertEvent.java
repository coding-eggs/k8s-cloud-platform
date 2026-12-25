package com.coding.data.models.k8s;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.util.Date;
import java.util.List;

/**
 * 告警事件（表 platform_alert_event）。**一次 firing 会话一行**。
 *
 * <p>设计见 docs/development/observability.md §4。
 *
 * <p><b>幂等键 = (clusterId, fingerprint, startsAt)</b>，理由见迁移文件的注释 —— 一句话：
 * fingerprint 单独不够（它跨会话不变），加 startsAt 才是一次会话。
 *
 * <p>查询时按集群、命名空间和告警首次发生时间核对当前有效分配。
 * 重复投递仅更新 receivedAt 等字段，不能将同名空间之前的告警归给新租户。
 *
 * <p>{@code namespace} 来自 Alertmanager payload 的 {@code labels.namespace}，是**规则作者自报的**。
 * 平台在下发 PrometheusRule 时代打这个标签（见 PrometheusRuleService），所以经平台建的规则可信；
 * 但租户 kubectl 直连建的规则可以伪造。**只能注入、不能读取**。
 */
@Schema(description = "告警事件及其通知投递状态")
@Data
public class PlatformAlertEvent {

    @Schema(description = "告警事件标识")
    private Long id;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "告警名称")
    private String alertname;

    @Schema(description = "严重级别")
    private String severity;

    /** firing | resolved */
    @Schema(description = "状态（firing | resolved）")
    private String status;

    @Schema(description = "告警指纹")
    private String fingerprint;

    /** 原始 labels 的 JSON 串（落库为 JSON 列） */
    @Schema(description = "原始 labels 的 JSON 串（落库为 JSON 列）")
    private String labels;

    /** 原始 annotations 的 JSON 串 */
    @Schema(description = "原始 annotations 的 JSON 串")
    private String annotations;

    /**
     * ⚠️ 必须带毫秒。全应用默认的 Date 格式是 {@code yyyy-MM-dd HH:mm:ss}（见 JsonMapperConfig），
     * 而列表的游标就是 {@code (startsAt, id)} —— 截到秒再回传，下一页的
     * {@code starts_at = cursor} 永远不成立，**「加载更多」会静默失效**（同一秒内的行再也翻不到）。
     */
    @Schema(description = "告警开始时间，保留毫秒")
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private Date startsAt;

    @Schema(description = "告警结束时间")
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private Date endsAt;

    @Schema(description = "告警接收时间")
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd HH:mm:ss.SSS")
    private Date receivedAt;

    /**
     * **查询时补的**，不落库、不参与 SQL：这条告警由哪个 PrometheusRule 的哪个组定义。
     *
     * <p>Alertmanager 的 payload 里没有 CR 名/组名，所以只能按 {@code (namespace, alertname)}
     * 反查 K8s 对象。规则改名或删除过的历史告警查不到 → 前端显示「—」。
     */
    @Schema(description = "定义该告警的 PrometheusRule 及规则组")
    private List<AlertSource> sources;

    /**
     * **查询时补的**，不落库：这条告警该用哪个通知方式（把 {@code labels.platform_notify}
     * 的渠道 code 翻成显示名）。
     *
     * <p>没有 label → null（前端显示「—（默认）」，表示它会走默认渠道）；
     * 有 label 但渠道已被删 → 回填 code 本身，让「配置坏了」看得见。
     */
    @Schema(description = "告警通知渠道名称")
    private String notifyChannelName;

    /**
     * **查询时补的**，不落库：这条告警**最新一次**投递的状态（PENDING / SENT / FAILED）。
     * null = 还没有投递记录（例如投递引擎还没跑到，或重启时丢在队列里）。
     */
    @Schema(description = "最近一次告警投递状态（PENDING / SENT / FAILED）")
    private String deliveryStatus;

    /** 最新一次投递失败的原因（只有 FAILED 时才有值） */
    @Schema(description = "最新一次投递失败的原因（只有 FAILED 时才有值）")
    private String deliveryError;

    /**
     * **查询时补的**，不落库：所在集群的显示名（列表/详情/通知正文都要「哪个集群」）。
     * 查不到就保持 null，前端回落到 clusterId。
     */
    @Schema(description = "告警所属集群的显示名称")
    private String clusterName;

    /**
     * **查询时补的**，不落库：这个命名空间归属的租户显示名。
     * null = 该命名空间没分配给任何租户（不是错误，管理员本来就该看得到这类告警）。
     */
    @Schema(description = "告警所在命名空间所属的租户名称")
    private String tenantName;
}
