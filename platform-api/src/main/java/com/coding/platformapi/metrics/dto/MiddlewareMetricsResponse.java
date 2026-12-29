package com.coding.platformapi.metrics.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 中间件实例的监控数据：四张**资源用量**图 + 若干条**业务指标**（按中间件类型声明）。
 *
 * <p>口径：该实例 selector 命中的**全部 Pod** 聚合（含 Operator 追加的侧车容器，不含 netns 影子容器）。
 * CPU=核、内存=字节、网络/磁盘=字节/秒；业务指标的单位由声明给出。
 *
 * @param cpu CPU 指标
 * @param memory 内存指标
 * @param network 网络指标
 * @param disk 磁盘指标
 * @param business 业务指标
 */
@Schema(description = "中间件实例的资源监控数据与业务指标")
public record MiddlewareMetricsResponse(
        @Schema(description = "CPU 指标") MetricSeriesResponse cpu,
        @Schema(description = "内存指标") MetricSeriesResponse memory,
        @Schema(description = "网络指标") MetricSeriesResponse network,
        @Schema(description = "磁盘指标") MetricSeriesResponse disk,
        @Schema(description = "业务指标") List<BusinessMetric> business) {

    /**
     * 未提供业务指标时返回空列表，仍保留四组资源用量曲线。
     *
     * @param cpu CPU 用量，单位为核
     * @param memory 内存用量，单位为字节
     * @param network 网络收发速率，单位为字节每秒
     * @param disk 磁盘读写速率，单位为字节每秒
     * @param business 产品定义的业务指标，可为空
     */
    public MiddlewareMetricsResponse {
        business = business == null ? List.of() : business;
    }

    /**
     * 一条业务指标。
     *
     * @param key             稳定标识（前端 key 用）
     * @param label           展示名（就绪消息 / 复制延迟 …）
     * @param data            序列（unit 已按声明填好）
     * @param kind            展示形态：CHART 时序图 / STAT 当前值 / STATE 状态标签
     * @param goodWhenNonZero 仅 STATE：value&gt;0 表示正常
     * @param goodLabel       仅 STATE：正常时显示的文字
     * @param badLabel        仅 STATE：异常时显示的文字
     */
    @Schema(description = "中间件的单项业务指标及展示信息")
    public record BusinessMetric(
            @Schema(description = "业务指标标识") String key,
            @Schema(description = "展示名（就绪消息 / 复制延迟 …）") String label,
            @Schema(description = "序列（unit 已按声明填好）") MetricSeriesResponse data,
            @Schema(description = "展示形态：CHART 时序图 / STAT 当前值 / STATE 状态标签") String kind,
            @Schema(description = "仅 STATE：value>0 表示正常") boolean goodWhenNonZero,
            @Schema(description = "仅 STATE：正常时显示的文字") String goodLabel,
            @Schema(description = "仅 STATE：异常时显示的文字") String badLabel) {
    }

    /** 没有任何 Pod（还没起来 / 已删）时的空结果：前端各图都显示「无数据」。 */
    public static MiddlewareMetricsResponse empty() {
        return new MiddlewareMetricsResponse(
                new MetricSeriesResponse("核", List.of()),
                new MetricSeriesResponse("字节", List.of()),
                new MetricSeriesResponse("字节/秒", List.of()),
                new MetricSeriesResponse("字节/秒", List.of()),
                List.of());
    }

    /** 补上业务指标（资源用量那四张已算好）。 */
    public MiddlewareMetricsResponse withBusiness(List<BusinessMetric> metrics) {
        return new MiddlewareMetricsResponse(cpu, memory, network, disk, metrics);
    }
}
