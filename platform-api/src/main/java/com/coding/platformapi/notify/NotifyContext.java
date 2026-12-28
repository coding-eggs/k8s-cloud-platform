package com.coding.platformapi.notify;

import com.coding.data.models.k8s.PlatformAlertEvent;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * 通知正文用的**上下文**：告警 payload 里没有、但邮件里必须说清楚的东西
 * （哪个集群、哪个租户、这条规则长什么样）。
 *
 * <p>为什么单独传而不是塞进 {@code PlatformAlertEvent}：表达式、租户名都是**投递时才算出来**的，
 * 塞进实体会让「落库的行」和「渲染所需的行」混成一个东西，还会漏进列表 API 的 JSON。
 *
 * @param clusterName 集群显示名（可能为 null，正文回落成 clusterId）
 * @param tenantIds   eventId → 租户 id（命名空间没分配给任何租户时缺键）
 * @param tenantNames eventId → 租户显示名
 * @param expressions eventId → PromQL 表达式（Prometheus 查不到时缺键）
 */
public record NotifyContext(String clusterName,
                            Map<Long, String> tenantIds,
                            Map<Long, String> tenantNames,
                            Map<Long, String> expressions) {

    public static final NotifyContext EMPTY =
            new NotifyContext(null, Map.of(), Map.of(), Map.of());
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 表达式匹配与收件人查询共用推送中的 CR 名。缺少注解时由调用方按各自规则降级。 */
    public static String ruleName(PlatformAlertEvent event) {
        return attribute(event.getAnnotations(), "platform_rule");
    }

    /** 只从告警标签中读渠道编码，未配置时由投递服务查找默认渠道。 */
    public static String channelCode(PlatformAlertEvent event) {
        return attribute(event.getLabels(), "platform_notify");
    }

    private static String attribute(String source, String key) {
        if (!StringUtils.hasText(source)) {
            return null;
        }
        try {
            String value = JSON.readTree(source).path(key).asString(null);
            return StringUtils.hasText(value) ? value : null;
        } catch (RuntimeException invalid) {
            // 历史 JSON 无法解析时视为未指定，避免记录可能包含敏感信息的原文。
            return null;
        }
    }

    /** eventId 为 null（没回查到 id 的行）时直接返回 null —— `Map.of()` 不接受 null 键，会 NPE。 */
    public String tenantId(Long eventId) {
        return eventId == null ? null : tenantIds.get(eventId);
    }

    /** 按事件标识查找租户名称。 */
    public String tenantName(Long eventId) {
        return eventId == null ? null : tenantNames.get(eventId);
    }

    /** 按事件标识查找告警表达式。 */
    public String expression(Long eventId) {
        return eventId == null ? null : expressions.get(eventId);
    }
}
