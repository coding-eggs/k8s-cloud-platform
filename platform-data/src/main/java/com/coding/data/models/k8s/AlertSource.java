package com.coding.data.models.k8s;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 告警的**来源规则**：由哪个 PrometheusRule 的哪个规则组定义的。
 *
 * <p>不是表字段 —— 查询时按 {@code (namespace, alertname)} 反查 PrometheusRule 补上，
 * 所以规则改名/删除之后的历史告警查不到（前端显示「—」），这是反查方案的固有边界。
 *
 * @param cr PrometheusRule 资源名称
 * @param group 规则组名称
 */
@Schema(description = "触发告警的 PrometheusRule 资源与规则组")
public record AlertSource(
        @Schema(description = "PrometheusRule 资源名称") String cr,
        @Schema(description = "规则组名称") String group) {
}
