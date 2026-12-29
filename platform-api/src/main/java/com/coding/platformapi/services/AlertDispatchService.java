package com.coding.platformapi.services;

import com.coding.data.mapper.alert.RuleNotifyMapper;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.alert.RuleNotify;
import com.coding.data.models.k8s.AlertSource;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.notify.AlertDeliveryService;
import com.coding.platformapi.notify.AlertDeliveryService.Audience;
import com.coding.platformapi.notify.AlertNotifyContextService;
import com.coding.platformapi.notify.DeliveryMessages;
import com.coding.platformapi.notify.NotifyContext;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.services.NotificationChannelService.availableTo;

/**
 * 告警入库后，异步选择渠道和收件人，按渠道、租户和收件人集合合并通知。
 *
 * <p>绑定渠道停用或属于其他租户时，优先使用租户默认渠道，再尝试全局默认渠道。
 * 没有可用渠道时跳过投递，没有有效收件人时记录失败。
 *
 * <p>{@link AlertDeliveryService} 按事件互斥，按事件、渠道和告警状态去重。
 * 外部发送和重试不占用 webhook 请求线程。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertDispatchService {

    /**
     * kube-prometheus-stack 的 Watchdog 是持续触发的链路心跳，只保留告警记录。
     */
    static final String WATCHDOG_ALERTNAME = "Watchdog";

    private final NotificationChannelService channels;
    private final RuleNotifyMapper bindings;
    private final RuleSourceResolver ruleSourceResolver;
    private final NotificationUserService userService;
    private final AlertNotifyContextService notifyContext;
    private final AlertDeliveryService delivery;
    private final JsonMapper json = JsonMapper.builder().build();

    /** 在过滤和渠道选择前处理整批事件，当前保留全部输入。 */
    protected List<PlatformAlertEvent> beforeSend(List<PlatformAlertEvent> events) {
        return events;
    }

    /**
     * 异步投递已落库的告警。渠道、规则和收件人选择互相隔离，投递结果不改变 webhook 的入库响应。
     *
     * @param clusterId 接收告警的集群
     * @param events 本次已入库的告警会话，允许为空
     */
    @Async("alertDispatchExecutor")
    public void dispatch(String clusterId, List<PlatformAlertEvent> events) {
        // 过滤未取得主键的事件和只供链路自检的 Watchdog，避免为它们创建投递记录。
        List<PlatformAlertEvent> candidates = candidates(clusterId, events);
        if (candidates.isEmpty()) {
            return;
        }

        // 一次计算租户归属和规则表达式，随后按租户选择渠道和收件人。
        NotifyContext context = notifyContext.build(clusterId, candidates);
        // 先选定渠道，真正构建邮件前再复查渠道是否被停用或转给其他租户。
        Map<String, List<PlatformAlertEvent>> batches = groupByChannel(candidates, context);
        // 未写入 CR 注解的事件才需要反查，同一租户和空间内的告警共享本批查询结果。
        Map<Long, String> rules = resolveRules(clusterId, batches, context);
        for (Map.Entry<String, List<PlatformAlertEvent>> batch : batches.entrySet()) {
            // 当前渠道的读取或投递异常不能阻断余下渠道。
            try {
                NotificationChannel channel = channels.resolveEnabled(batch.getKey());
                // 按最新渠道归属过滤，再按租户和邮箱列表分组。无可用渠道时不写失败记录。
                Map<Audience, List<PlatformAlertEvent>> groups = groupByAudience(
                        channel, batch.getValue(), context, rules);
                // 每组邮件独立领取、复核状态和重试，只有实际领取成功的事件能进入正文。
                groups.forEach((audience, rows) -> delivery.sendBatch(clusterId, channel, audience, rows, context));
            } catch (RuntimeException error) {
                log.warn("告警渠道处理失败，集群={}，渠道={}，异常类型={}",
                        clusterId, batch.getKey(), error.getClass().getSimpleName());
            }
        }
    }

    private List<PlatformAlertEvent> candidates(String clusterId, List<PlatformAlertEvent> events) {
        if (!StringUtils.hasText(clusterId) || events == null || events.isEmpty()) {
            return List.of();
        }
        List<PlatformAlertEvent> filtered = beforeSend(events);
        if (filtered == null || filtered.isEmpty()) {
            return List.of();
        }
        // 归属、收件人和投递记录都必须来自入口指定的同一集群。
        return filtered.stream().filter(e -> e != null && e.getId() != null && clusterId.equals(e.getClusterId()))
                .filter(e -> !WATCHDOG_ALERTNAME.equals(e.getAlertname())).toList();
    }

    /** 失效或跨租户的显式绑定回落租户默认、全局默认。主动关闭全部渠道时不计为发送失败。 */
    private Map<String, List<PlatformAlertEvent>> groupByChannel(List<PlatformAlertEvent> events, NotifyContext context) {
        Map<String, List<PlatformAlertEvent>> batches = new LinkedHashMap<>();
        for (PlatformAlertEvent event : events) {
            // 单条渠道配置读取失败时不能擅自改用另一个渠道。
            NotificationChannel channel = selectChannel(event, context.tenantId(event.getId()));
            if (channel != null) {
                batches.computeIfAbsent(channel.getCode(), key -> new ArrayList<>()).add(event);
            }
        }
        return batches;
    }

    private NotificationChannel selectChannel(PlatformAlertEvent event, String tenantId) {
        try {
            // 显式渠道只有在启用且属于本租户或全局时才生效。
            NotificationChannel channel = channels.resolveEnabled(NotifyContext.channelCode(event));
            if (channel != null && !availableTo(channel, tenantId)) {
                log.warn("告警渠道归属不符，回落默认渠道，事件={}，渠道={}", event.getId(), channel.getCode());
            }
            return availableTo(channel, tenantId) ? channel : channels.defaultFor(tenantId);
        } catch (RuntimeException error) {
            log.warn("告警渠道查询失败，事件={}，异常类型={}", event.getId(), error.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 异步任务没有用户会话。已有注解的事件直接使用 CR 名，其他事件只使用唯一来源。
     * 无当前租户时沿用平台规则查询，历史告警的用户绑定仍须在收件人查询时过滤。
     */
    private Map<Long, String> resolveRules(String clusterId, Map<String, List<PlatformAlertEvent>> batches,
                                           NotifyContext context) {
        Map<Long, String> rules = new HashMap<>();
        Map<SourceScope, List<PlatformAlertEvent>> missing = new LinkedHashMap<>();
        for (PlatformAlertEvent event : batches.values().stream().flatMap(List::stream).toList()) {
            String name = NotifyContext.ruleName(event);
            if (name != null) {
                rules.put(event.getId(), name);
                continue;
            }
            String tenantId = context.tenantId(event.getId());
            // 平台查询一次读取整个集群，租户查询严格限制在当前空间。
            SourceScope scope = new SourceScope(tenantId, tenantId == null ? null : event.getNamespace());
            missing.computeIfAbsent(scope, key -> new ArrayList<>()).add(event);
        }
        for (Map.Entry<SourceScope, List<PlatformAlertEvent>> group : missing.entrySet()) {
            // 一个空间反查失败时，仅该空间改用管理员兜底。
            try {
                Map<String, List<AlertSource>> index = ruleSourceResolver.resolve(
                        clusterId, group.getKey().tenantId(), group.getValue());
                group.getValue().forEach(event -> rules.put(event.getId(), RuleSourceResolver.uniqueCr(index, event)));
            } catch (RuntimeException error) {
                log.warn("告警规则反查失败，集群={}，异常类型={}", clusterId, error.getClass().getSimpleName());
            }
        }
        return rules;
    }

    /** 按租户和可用邮箱集合合并。单条绑定查询失败时保留失败记录，其他邮件继续处理。 */
    private Map<Audience, List<PlatformAlertEvent>> groupByAudience(
            NotificationChannel channel, List<PlatformAlertEvent> events, NotifyContext context,
            Map<Long, String> rules) {
        Map<RuleScope, List<String>> recipients = new HashMap<>();
        Map<Audience, List<PlatformAlertEvent>> groups = new LinkedHashMap<>();
        for (PlatformAlertEvent event : events) {
            String tenantId = context.tenantId(event.getId());
            if (!availableTo(channel, tenantId)) {
                continue;
            }
            RuleScope rule = new RuleScope(tenantId, event.getNamespace(), rules.get(event.getId()));
            // 同批同一规则只查一次绑定，读取异常不缓存，避免污染后续事件。
            try {
                List<String> emails = recipients.computeIfAbsent(rule, key -> recipientsFor(event.getClusterId(), key));
                groups.computeIfAbsent(new Audience(tenantId, emails), key -> new ArrayList<>()).add(event);
            } catch (RuntimeException error) {
                log.warn("告警收件人查询失败，事件={}，异常类型={}", event.getId(), error.getClass().getSimpleName());
                delivery.reject(event, channel, DeliveryMessages.RECIPIENT_LOOKUP);
            }
        }
        return groups;
    }

    /**
     * 一批来源查询的权限范围。
     *
     * @param tenantId 事件发生时的当前租户，无法归属时为空
     * @param namespace 租户查询的空间，平台批量查询时为空
     */
    private record SourceScope(String tenantId, String namespace) {}

    /**
     * 按租户、命名空间和规则名定位通知规则。
     *
     * @param tenantId 租户标识
     * @param namespace 命名空间名称
     * @param ruleName 告警规则名称
     */
    private record RuleScope(String tenantId, String namespace, String ruleName) {}

    /** 绑定的用户仍可能已停用或没有邮箱，每一级都以最终能发送的邮箱为准。 */
    private List<String> recipientsFor(String clusterId, RuleScope rule) {
        // 只在能定位平台规则时，按集群、命名空间和规则名查找通知绑定。
        RuleNotify binding = rule.ruleName() == null ? null
                : bindings.selectByRule(clusterId, rule.namespace(), rule.ruleName());
        // 保存后可能撤销成员资格。当前无归属的历史事件只允许平台管理员。
        List<String> ids = binding == null ? List.of()
                : userService.boundRecipientIds(rule.tenantId(), parseIds(binding.getUserIds()));
        // 仅将筛选后仍有可用邮箱的用户作为收件人，空结果才继续查管理员。
        List<String> emails = ids.isEmpty() ? List.of() : usableEmails(ids);
        if (emails.isEmpty() && rule.tenantId() != null) {
            // 绑定没有可用邮箱时，先查当前租户管理员。
            emails = usableEmails(userService.tenantAdminUserIds(rule.tenantId()));
        }
        if (emails.isEmpty()) {
            // 平台管理员是最后一级兜底。仍为空时由投递服务记录无有效收件人。
            emails = usableEmails(userService.platformAdminUserIds());
        }
        return emails.stream().distinct().sorted().toList();
    }

    /** 按发送器使用的邮件地址语法过滤，防止一个无效地址使整封通知构建失败。 */
    private List<String> usableEmails(List<String> ids) {
        return userService.emailsOf(ids).stream().filter(AlertDispatchService::isSingleMailbox).toList();
    }

    /** 每个账号只能对应一个邮箱，不能借用地址组或换行扩展收件人。 */
    private static boolean isSingleMailbox(String address) {
        if (!StringUtils.hasText(address) || address.indexOf('\r') >= 0 || address.indexOf('\n') >= 0) {
            return false;
        }
        try {
            return !new InternetAddress(address, true).isGroup();
        } catch (AddressException invalid) {
            // 格式错误按没有可用邮箱处理，异常中包含地址原文。
            return false;
        }
    }

    private List<String> parseIds(String jsonIds) {
        if (!StringUtils.hasText(jsonIds)) {
            return List.of();
        }
        try {
            List<String> ids = json.readValue(jsonIds, new TypeReference<List<String>>() {});
            return ids == null ? List.of() : ids;
        } catch (RuntimeException invalid) {
            // 兼容无法解析的历史绑定，按没有指定收件人处理。
            return List.of();
        }
    }
}
