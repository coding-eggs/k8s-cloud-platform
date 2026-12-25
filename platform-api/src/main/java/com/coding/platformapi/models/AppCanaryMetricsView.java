package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;

/**
 * 灰度面板指标：按来源分两组（内部灰度设计 §6），每组两个版本各一组即时值，查不到为 null（前端显示「暂无数据」）。
 * HTTP：rps（请求/秒）、errorRate（5xx 占比 0-1）、p50 / p99（毫秒）；TCP：cps（新建连接/秒）、bytes（收发字节/秒）。
 *
 * @param window 指标统计窗口
 * @param protocol 流量协议
 * @param internal 经 waypoint 的集群内调用；应用线上设置非 L7 网格时为 null
 * @param external 网关进来的；服务没有网关暴露时为 null
 */
@Schema(description = "应用灰度发布的流量监控指标")
public record AppCanaryMetricsView(
        @Schema(description = "指标统计窗口") String window,
        @Schema(description = "流量协议") String protocol,
        @Schema(description = "经 waypoint 的集群内调用；应用线上设置非 L7 网格时为 null") Group internal,
        @Schema(description = "网关进来的；服务没有网关暴露时为 null") Group external) {

    /**
     * 同一指标下稳定版本和灰度版本的对照。
     *
     * @param stable 稳定版本指标
     * @param canary 灰度版本指标
     */
    @Schema(name = "AppCanaryMetricsGroup", description = "同一指标下稳定版本和灰度版本的对比")
    public record Group(
            @Schema(description = "稳定版本指标") Map<String, Double> stable,
            @Schema(description = "灰度版本指标") Map<String, Double> canary) {
    }
}
