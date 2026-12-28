package com.coding.platformapi.notify;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.metrics.PromRulesClient;
import com.coding.platformapi.metrics.PromRulesClient.AlertExpression;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 算出「这条告警属于谁、规则长什么样」—— 告警列表的归属列与通知正文共用同一份口径。
 *
 * <p>两个入口：
 * <ul>
 *   <li>{@link #ownership} —— 只要集群名 + 租户（列表/详情用，零外部调用）；</li>
 *   <li>{@link #build} —— 再加 PromQL 表达式（通知正文用，会打一次 Prometheus）。</li>
 * </ul>
 * 两处都**永不抛**：拿不到就留空，页面/邮件少一行，而不是整条链路 500。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertNotifyContextService {

    private final K8sClusterMapper clusters;
    private final PlatformTenantMapper tenants;
    private final PlatformTenantNamespaceMapper allocs;
    private final PromRulesClient promRules;

    /** 只算归属（集群名 + 租户 id/名）。命名空间 → 租户的映射**只查一次**分配表。 */
    public NotifyContext ownership(String clusterId, List<PlatformAlertEvent> events) {
        if (events == null || events.isEmpty()) {
            return NotifyContext.EMPTY;
        }
        String clusterName = null;
        try {
            K8sCluster cluster = clusters.selectByPrimaryKey(clusterId);
            if (cluster != null) {
                clusterName = cluster.getClusterName();
            }
        } catch (Exception e) {
            log.warn("读集群信息失败，集群={}，异常类型={}", clusterId, e.getClass().getSimpleName());
        }

        // 整批共用一份当前分配表，随后逐条核对分配时间，避免把历史事件归给新租户。
        Map<String, PlatformTenantNamespace> allocations = currentAllocations(clusterId);

        Map<Long, String> tenantIds = new HashMap<>();
        Map<Long, String> tenantNames = new HashMap<>();
        Map<String, String> nameCache = new HashMap<>();
        for (PlatformAlertEvent e : events) {
            if (e == null || e.getId() == null || !StringUtils.hasText(e.getNamespace())) {
                continue;
            }
            PlatformTenantNamespace allocation = allocations.get(e.getNamespace());
            // 与告警列表的 CurrentAlertAllocation 一致。重发的旧告警不归给同名空间的新租户。
            if (allocation == null || allocation.getCreateTime() == null || e.getStartsAt() == null
                    || e.getStartsAt().before(allocation.getCreateTime())) {
                continue;
            }
            String tenantId = allocation.getTenantId();
            tenantIds.put(e.getId(), tenantId);
            tenantNames.put(e.getId(), nameCache.computeIfAbsent(tenantId, this::tenantName));
        }
        return new NotifyContext(clusterName, tenantIds, tenantNames, Map.of());
    }

    private Map<String, PlatformTenantNamespace> currentAllocations(String clusterId) {
        List<PlatformTenantNamespace> rows;
        try {
            rows = allocs.listActiveByCluster(clusterId);
        } catch (RuntimeException error) {
            log.warn("读命名空间分配失败，集群={}，异常类型={}", clusterId, error.getClass().getSimpleName());
            return Map.of();
        }
        Map<String, PlatformTenantNamespace> allocations = new HashMap<>();
        if (rows == null) {
            return allocations;
        }
        for (PlatformTenantNamespace row : rows) {
            if (row != null && StringUtils.hasText(row.getNamespace()) && StringUtils.hasText(row.getTenantId())) {
                allocations.putIfAbsent(row.getNamespace(), row);
            }
        }
        return allocations;
    }

    /** 在 {@link #ownership} 之上补每条告警的 PromQL 表达式（一次 Prometheus 调用覆盖整批）。 */
    public NotifyContext build(String clusterId, List<PlatformAlertEvent> events) {
        NotifyContext base = ownership(clusterId, events);
        if (events == null || events.isEmpty()) {
            return base;
        }
        // 保留空间和规则来源；同名告警只有能唯一定位时才在邮件中附加表达式。
        Map<ExpressionKey, String> expressions = expressions(clusterId);
        if (expressions.isEmpty()) {
            return base;
        }
        Map<Long, String> perEvent = new HashMap<>();
        for (PlatformAlertEvent e : events) {
            if (e == null || e.getId() == null || !StringUtils.hasText(e.getAlertname())) {
                continue;
            }
            // 已指定 CR 的事件不能退到同名的其他 CR，未指定时只匹配本空间唯一的同名告警。
            String expr = expressions.get(new ExpressionKey(e.getNamespace(), NotifyContext.ruleName(e), e.getAlertname()));
            if (StringUtils.hasText(expr)) {
                perEvent.put(e.getId(), expr);
            }
        }
        return new NotifyContext(base.clusterName(), base.tenantIds(), base.tenantNames(), perEvent);
    }

    /**
     * 同一集群中的表达式查询条件。
     *
     * @param namespace 告警的命名空间，为空时只匹配没有空间标签的规则
     * @param ruleName 注解指定的 CR 名，为空时要求空间内的告警名唯一
     * @param alertName 规则声明的告警名称
     */
    private record ExpressionKey(String namespace, String ruleName, String alertName) {}

    /** 同一个查询条件重复出现即不再可用，包括其中一条规则没有返回表达式的情况。 */
    private Map<ExpressionKey, String> expressions(String clusterId) {
        try {
            K8sCluster cluster = clusters.selectByPrimaryKey(clusterId);
            if (cluster == null || !StringUtils.hasText(cluster.getPrometheusUrl())) {
                return Map.of();
            }
            String base = cluster.getPrometheusUrl().replaceAll("/+$", "");
            Map<ExpressionKey, String> index = new HashMap<>();
            // 同一批只读取一次规则，保留完整条件和缺少 CR 时的候选。空值表示无法确定，不能再被覆盖。
            for (AlertExpression rule : promRules.alertExpressions(base)) {
                indexExpression(index, rule);
            }
            return index;
        } catch (Exception e) {
            log.warn("告警表达式不可用，集群={}，异常类型={}", clusterId, e.getClass().getSimpleName());
            return Map.of();
        }
    }

    private static void indexExpression(Map<ExpressionKey, String> index, AlertExpression rule) {
        String expression = rule.query() == null ? "" : rule.query();
        index.merge(new ExpressionKey(rule.namespace(), null, rule.alertName()), expression, (first, second) -> "");
        if (StringUtils.hasText(rule.ruleName())) {
            index.merge(new ExpressionKey(rule.namespace(), rule.ruleName(), rule.alertName()),
                    expression, (first, second) -> "");
        }
    }

    /** 租户显示名；查不到就回 id（宁可难看，也不要在邮件里留空）。 */
    private String tenantName(String tenantId) {
        try {
            PlatformTenant t = tenants.selectByPrimaryKey(tenantId);
            if (t != null && StringUtils.hasText(t.getName())) {
                return t.getName();
            }
        } catch (Exception e) {
            log.warn("读租户信息失败，租户={}，异常类型={}", tenantId, e.getClass().getSimpleName());
        }
        return tenantId;
    }
}
