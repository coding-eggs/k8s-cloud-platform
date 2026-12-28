package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.data.models.k8s.AlertSource;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 根据命名空间和告警名反查定义告警的 PrometheusRule 及规则组。
 *
 * <p>告警列表展示所有匹配来源。投递时优先使用推送的 {@code platform_rule} 注解，
 * 缺少注解时只使用能定位到唯一 CR 的结果，以免选错收件人绑定。
 *
 * <p>查询基于集群当前的规则，规则改名或删除后历史告警可能不再匹配。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RuleSourceResolver {

    private final K8sClient k8s;

    /**
     * 批量反查。key = {@link #key(String, String)}，value = 去重后的来源列表。
     *
     * <p><b>返回 {@code null} = 没做成反查</b>（没有 clusterId / 拉规则失败）——
     * 与「查了但没有匹配」的**空 map** 区分开：前者调用方应把「来源」留成 null，
     * 后者才是空数组。这个区分是 API 契约的一部分（前端据此显示「—」的不同含义），
     * 别为了少一个 null 判断把它抹掉。
     */
    public Map<String, List<AlertSource>> resolve(String clusterId, String tenantId,
                                                  List<PlatformAlertEvent> rows) {
        if (rows == null || rows.isEmpty() || !StringUtils.hasText(clusterId)) {
            return null;
        }
        List<PrometheusRuleDTO> rules;
        try {
            rules = loadRules(rows, clusterId, tenantId);
        } catch (Exception e) {
            log.warn("反查告警来源失败，集群={}，异常类型={}", clusterId, e.getClass().getSimpleName());
            return null;
        }

        // 同一 CR、组和告警名只保留一次，不同来源全部留给列表展示和通知歧义判断。
        Map<String, LinkedHashSet<AlertSource>> index = new HashMap<>();
        for (PrometheusRuleDTO cr : rules) {
            if (cr == null || cr.getGroups() == null) {
                continue;
            }
            for (PrometheusRuleDTO.Group group : cr.getGroups()) {
                indexGroup(index, cr, group);
            }
        }

        Map<String, List<AlertSource>> out = new HashMap<>();
        index.forEach((k, v) -> out.put(k, List.copyOf(v)));
        return out;
    }

    /** recording 规则不产生告警，不参与来源匹配。 */
    private static void indexGroup(Map<String, LinkedHashSet<AlertSource>> index,
                                   PrometheusRuleDTO cr, PrometheusRuleDTO.Group group) {
        if (group == null || group.getRules() == null) {
            return;
        }
        AlertSource source = new AlertSource(cr.getName(), group.getName());
        for (PrometheusRuleDTO.Rule rule : group.getRules()) {
            if (rule != null && StringUtils.hasText(rule.getAlert())) {
                String key = key(cr.getNamespace(), rule.getAlert());
                index.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(source);
            }
        }
    }

    /** 查询告警所属的唯一 CR，来源不明或存在歧义时返回 null。 */
    public String crNameOf(String clusterId, String tenantId, PlatformAlertEvent e) {
        if (e == null) {
            return null;
        }
        Map<String, List<AlertSource>> index = resolve(clusterId, tenantId, List.of(e));
        return uniqueCr(index, e);
    }

    /** 多个组可以属于同一个 CR。不同 CR 对应不同收件人绑定，不能依赖集群列表顺序。 */
    static String uniqueCr(Map<String, List<AlertSource>> index, PlatformAlertEvent event) {
        if (index == null) {
            return null;
        }
        List<AlertSource> hits = index.getOrDefault(key(event.getNamespace(), event.getAlertname()), List.of());
        String cr = null;
        for (AlertSource source : hits) {
            if (!StringUtils.hasText(source.cr()) || cr != null && !cr.equals(source.cr())) {
                return null;
            }
            cr = source.cr();
        }
        return cr;
    }

    /**
     * 索引键：{@code namespace + '\0' + alertname}。
     * 用 {@code \0} 而不是 {@code "|"} —— 两者都可能出现在告警名里，分隔符撞了就串行。
     */
    public static String key(String namespace, String alertname) {
        return (namespace == null ? "" : namespace) + "\u0000" + (alertname == null ? "" : alertname);
    }

    /** 拉规则：租户按结果里出现的 namespace 逐个 list；平台管理员一次 listAll。 */
    private List<PrometheusRuleDTO> loadRules(List<PlatformAlertEvent> rows, String clusterId, String tenantId) {
        if (StringUtils.hasText(tenantId)) {
            List<PrometheusRuleDTO> out = new ArrayList<>();
            List<String> namespaces = rows.stream()
                    .map(PlatformAlertEvent::getNamespace)
                    .filter(StringUtils::hasText)
                    .distinct()
                    .toList();
            for (String ns : namespaces) {
                PrometheusRuleDTO q = new PrometheusRuleDTO();
                q.setClusterId(clusterId);
                q.setTenantId(tenantId);
                q.setNamespace(ns);
                out.addAll(k8s.list(q));
            }
            return out;
        }
        PrometheusRuleDTO q = new PrometheusRuleDTO();
        q.setClusterId(clusterId);
        return k8s.listAll(q);
    }
}
