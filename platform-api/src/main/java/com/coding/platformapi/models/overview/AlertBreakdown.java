package com.coding.platformapi.models.overview;

import java.util.List;
import java.util.Map;

/**
 * 告警计数及其定位范围。namespace 为空时表示无命名空间标签。
 *
 * @param total 告警总数
 * @param byStatus 按状态统计的告警数
 * @param byNamespace 按命名空间统计的告警数
 */
public record AlertBreakdown(long total, Map<String, Long> byStatus, List<NamespaceAlerts> byNamespace) {
    /**
     * 按集群和命名空间汇总的告警统计。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param total 告警总数
     * @param byStatus 各状态的告警数
     */
    public record NamespaceAlerts(String clusterId, String namespace, long total, Map<String, Long> byStatus) {}
}
