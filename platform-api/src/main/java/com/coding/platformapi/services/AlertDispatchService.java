package com.coding.platformapi.services;

import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.mapper.alert.RuleNotifyMapper;
import com.coding.data.models.alert.AlertDelivery;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.alert.RuleNotify;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.notify.AlertNotifyContextService;
import com.coding.platformapi.notify.NotificationSender;
import com.coding.platformapi.notify.NotifyContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警投递引擎：告警落库后决定「用哪个渠道、发给谁、发没发出去」。
 *
 * <p>四条不变量，每条都对应一类「错了不会报错、只会静默少发」的事故：
 * <ol>
 *   <li><b>幂等</b>：{@code platform_alert_delivery} 的唯一键是去重键。Alertmanager 的
 *       {@code repeat_interval} 会重推同一条告警，第二次必须什么都不发。</li>
 *   <li><b>不跨租户</b>：规则租户 ≠ 渠道租户（且渠道非全局）时回落默认渠道，绝不把 A 租户的
 *       告警发到 B 租户配置的收件人那里。</li>
 *   <li><b>停用 = 关闭</b>：只有「存在且启用」的渠道算可用（{@code resolveEnabled}）；绑定的渠道
 *       停用后回落默认，默认也停用/未配置就<b>整条不投递、也不写 FAILED</b> —— 这是用户主动
 *       「暂时关闭告警」的形态，不是故障。</li>
 *   <li><b>不静默（在有渠道的前提下）</b>：没有收件人 / 发送失败都落一条 FAILED 记录，
 *       失败原因进 {@code last_error} —— 「以为发了」比「没发」更难查。</li>
 * </ol>
 *
 * <p>投递失败**绝不影响** webhook 的 200：它跑在 {@code alertDispatchExecutor} 上。
 */
@Slf4j
@Service
public class AlertDispatchService {

    /**
     * kube-prometheus-stack 的 dead-man's switch：表达式是 {@code vector(1)}，**恒 firing、永不 resolved**。
     * 它是给 Alertmanager 用的心跳（停了才说明告警链路坏了），不是给人看的事件 ——
     * 只留告警记录，**不投递**。
     */
    static final String WATCHDOG_ALERTNAME = "Watchdog";

    private static final int MAX_ATTEMPTS = 3;
    private static final long[] BACKOFF_MS = {1_000, 5_000, 30_000};
    private static final int MAX_ERROR_LEN = 1000;

    private final NotificationChannelService channels;
    private final RuleNotifyMapper bindings;
    private final RuleSourceResolver ruleSourceResolver;
    private final AlertDeliveryMapper deliveries;
    private final NotificationUserService userService;
    /** 集群名 / 租户 / 表达式 —— 告警 payload 里没有，通知正文与归属都要 */
    private final AlertNotifyContextService notifyContext;
    private final Map<String, NotificationSender> senders;
    private final JsonMapper json = JsonMapper.builder().build();

    public AlertDispatchService(NotificationChannelService channels,
                                RuleNotifyMapper bindings,
                                RuleSourceResolver ruleSourceResolver,
                                AlertDeliveryMapper deliveries,
                                NotificationUserService userService,
                                AlertNotifyContextService notifyContext,
                                List<NotificationSender> senders) {
        this.channels = channels;
        this.bindings = bindings;
        this.ruleSourceResolver = ruleSourceResolver;
        this.deliveries = deliveries;
        this.userService = userService;
        this.notifyContext = notifyContext;
        Map<String, NotificationSender> byType = new HashMap<>();
        for (NotificationSender s : senders) {
            byType.put(s.type(), s);
        }
        this.senders = Map.copyOf(byType);
    }

    /** 发送前钩子：本轮原样返回。**告警压制挂在这里**（下一轮）。 */
    protected List<PlatformAlertEvent> beforeSend(List<PlatformAlertEvent> events) {
        return events;
    }

    /**
     * 按通知规则选择渠道和接收人，处理告警投递及其结果。
     *
     * @param clusterId 目标集群标识
     */
    @Async("alertDispatchExecutor")
    public void dispatch(String clusterId, List<PlatformAlertEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        List<PlatformAlertEvent> toSend = beforeSend(events);
        if (toSend == null || toSend.isEmpty()) {
            return;
        }
        // 没有 id 的行没法记投递（唯一键要用 event_id）—— 宁可少发一封，也不要写坏一行
        toSend = toSend.stream().filter(e -> e != null && e.getId() != null).toList();
        if (toSend.isEmpty()) {
            log.warn("这一批告警都没有 id，跳过投递");
            return;
        }
        // Watchdog 只落库不通知（见常量注释）；整批都是它就直接结束，连投递记录都不写
        toSend = toSend.stream()
                .filter(e -> !WATCHDOG_ALERTNAME.equals(e.getAlertname()))
                .toList();
        if (toSend.isEmpty()) {
            return;
        }

        // 0) 归属与表达式：一次算好，渠道决策、收件人、正文三处共用
        NotifyContext context = notifyContext.build(clusterId, toSend);

        // 1) 决定每条告警走哪个渠道
        Map<String, List<PlatformAlertEvent>> byChannel = new LinkedHashMap<>();
        int noUsableChannel = 0;
        for (PlatformAlertEvent e : toSend) {
            String tenantId = context.tenantId(e.getId());
            // 停用的渠道等于不存在：已绑定的规则也不再走它
            NotificationChannel c = channels.resolveEnabled(mapValue(e.getLabels(), "platform_notify"));
            // 跨租户：规则租户与渠道租户不一致（且渠道非全局）→ 不允许，回落默认
            if (c != null && StringUtils.hasText(c.getTenantId()) && !c.getTenantId().equals(tenantId)) {
                log.warn("规则绑定了其他租户的通知方式，回落默认（code={} tenant={}）", c.getCode(), tenantId);
                c = null;
            }
            if (c == null) {
                c = channels.defaultFor(tenantId);
            }
            if (c == null) {
                // 没有可用的通知方式 = 用户主动关掉了告警通知。**不写 FAILED** ——
                // 否则告警列表会为每一条告警报一次「未配置通知渠道」，把主动关闭演成故障。
                noUsableChannel++;
                continue;
            }
            byChannel.computeIfAbsent(c.getCode(), k -> new ArrayList<>()).add(e);
        }
        if (noUsableChannel > 0) {
            log.info("集群 {} 有 {} 条告警没有可用的通知方式（未配置或已全部停用），按「暂时关闭告警」跳过投递",
                    clusterId, noUsableChannel);
        }

        // 2) 按渠道合并发送
        for (Map.Entry<String, List<PlatformAlertEvent>> entry : byChannel.entrySet()) {
            List<PlatformAlertEvent> batch = entry.getValue();
            // 本轮内被停用/删除：按「没有可用的通知方式」处理，同样不记投递
            NotificationChannel channel = channels.resolveEnabled(entry.getKey());
            if (channel == null) {
                log.info("通知方式 {} 已不可用，跳过 {} 条告警", entry.getKey(), batch.size());
                continue;
            }

            // 按投递记录去重，同一渠道只有租户和收件人均相同的告警才合并发送。
            Map<RuleScope, List<String>> recipientsByRule = new HashMap<>();
            Map<Audience, List<Pending>> groups = new LinkedHashMap<>();
            for (PlatformAlertEvent e : batch) {
                String tenantId = context.tenantId(e.getId());
                if (StringUtils.hasText(channel.getTenantId()) && !channel.getTenantId().equals(tenantId)) {
                    continue;
                }
                AlertDelivery d = new AlertDelivery();
                d.setEventId(e.getId());
                d.setChannelCode(channel.getCode());
                d.setAlertStatus(e.getStatus());
                d.setStatus("PENDING");
                d.setCreatedAt(new Date());
                if (deliveries.insertIfAbsent(d) != 1) {
                    continue;
                }

                // 异步投递没有用户会话，优先从规则注解获取 CR 名。
                String ruleName = mapValue(e.getAnnotations(), "platform_rule");
                if (!StringUtils.hasText(ruleName)) {
                    ruleName = ruleSourceResolver.crNameOf(clusterId, tenantId, e);
                }
                RuleScope rule = new RuleScope(tenantId, e.getNamespace(), ruleName);
                List<String> recipients = recipientsByRule.computeIfAbsent(rule, key -> recipientsFor(clusterId, key));
                if (recipients.isEmpty()) {
                    deliveries.markFailed(d.getId(), "无有效收件人", 0);
                    continue;
                }
                groups.computeIfAbsent(new Audience(tenantId, recipients), key -> new ArrayList<>())
                        .add(new Pending(e, d));
            }
            groups.forEach((audience, pending) -> sendBatch(channel, audience.recipients(), pending, context));
        }
    }

    /**
     * 按租户、命名空间和规则名定位通知规则。
     *
     * @param tenantId 租户标识
     * @param namespace 命名空间名称
     * @param ruleName 告警规则名称
     */
    private record RuleScope(String tenantId, String namespace, String ruleName) {}
    /**
     * 当前租户下的接收人集合。
     *
     * @param tenantId 租户标识
     * @param recipients 通知接收者
     */
    private record Audience(String tenantId, List<String> recipients) {}
    /**
     * 把待通知事件与对应投递记录关联起来。
     *
     * @param event 待处理的告警事件
     * @param delivery 通知投递记录
     */
    private record Pending(PlatformAlertEvent event, AlertDelivery delivery) {}

    /** 按本批告警的渠道和接收人执行投递。 */
    private void sendBatch(NotificationChannel channel, List<String> recipients, List<Pending> pending,
                           NotifyContext context) {
        List<PlatformAlertEvent> mailEvents = pending.stream().map(Pending::event).toList();
        List<AlertDelivery> claimed = pending.stream().map(Pending::delivery).toList();
        NotificationSender sender = senders.get(channel.getType());
        if (sender == null) {
            String reason = "不支持的通知类型: " + channel.getType();
            claimed.forEach(d -> deliveries.markFailed(d.getId(), reason, 0));
            return;
        }
        int attempts = 0;
        Exception last = null;
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            attempts++;
            try {
                sender.send(channel, recipients, mailEvents, context);
                last = null;
                break;
            } catch (Exception ex) {
                last = ex;
                log.warn("告警投递失败（channel={} attempt={}）: {}",
                        channel.getCode(), attempts, ex.getMessage());
                if (i < MAX_ATTEMPTS - 1) {
                    sleep(BACKOFF_MS[i]);
                }
            }
        }
        if (last == null) {
            claimed.forEach(d -> deliveries.markSent(d.getId()));
        } else {
            String msg = truncate(last.getMessage() == null
                    ? last.getClass().getSimpleName() : last.getMessage());
            int n = attempts;
            claimed.forEach(d -> deliveries.markFailed(d.getId(), msg, n));
        }
    }

    private List<String> recipientsFor(String clusterId, RuleScope rule) {
        RuleNotify binding = rule.ruleName() == null ? null
                : bindings.selectByRule(clusterId, rule.namespace(), rule.ruleName());
        List<String> userIds = binding == null ? List.of()
                : userService.boundRecipientIds(rule.tenantId(), parseIds(binding.getUserIds()));
        // 租户规则没有有效收件人时先选租户管理员。最终邮箱列表仍为空时才取平台管理员邮箱。
        if (userIds.isEmpty() && rule.tenantId() != null) {
            userIds = userService.tenantAdminUserIds(rule.tenantId());
        }
        List<String> emails = userService.emailsOf(userIds);
        if (emails.isEmpty()) {
            emails = userService.emailsOf(userService.platformAdminUserIds());
        }
        return emails.stream().distinct().sorted().toList();
    }

    private List<String> parseIds(String jsonIds) {
        if (!StringUtils.hasText(jsonIds)) {
            return List.of();
        }
        try {
            return json.readValue(jsonIds, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 从 labels / annotations 的 JSON 串里取一个键；空串、坏 JSON 一律返回 null。 */
    private String mapValue(String jsonText, String key) {
        if (!StringUtils.hasText(jsonText)) {
            return null;
        }
        try {
            Map<String, String> m = json.readValue(jsonText,
                    new TypeReference<LinkedHashMap<String, String>>() {});
            return m == null ? null : m.get(key);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_ERROR_LEN ? s : s.substring(0, MAX_ERROR_LEN);
    }

    /** 退避等待。包级可见/可覆写：测试里替换掉，不真等 36 秒。 */
    protected void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
        }
    }
}
