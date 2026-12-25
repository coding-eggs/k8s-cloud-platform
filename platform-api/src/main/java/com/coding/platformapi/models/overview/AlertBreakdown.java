package com.coding.platformapi.models.overview;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

/**
 * 告警计数及其定位范围。namespace 为空时表示无命名空间标签。
 *
 * @param total 告警总数
 * @param byStatus 按状态统计的告警数
 * @param byNamespace 按命名空间统计的告警数
 */
@Schema(description = "按状态和命名空间汇总的告警数量")
public record AlertBreakdown(
        @Schema(description = "告警总数") long total,
        @Schema(description = "按状态统计的告警数") Map<String, Long> byStatus,
        @Schema(description = "按命名空间统计的告警数") List<NamespaceAlerts> byNamespace) {
    /**
     * 按集群和命名空间汇总的告警统计。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param total 告警总数
     * @param byStatus 各状态的告警数
     */
    @Schema(description = "单个集群命名空间内的告警总数与状态分布")
    public record NamespaceAlerts(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "告警总数") long total,
            @Schema(description = "各状态的告警数") Map<String, Long> byStatus) {}
}
