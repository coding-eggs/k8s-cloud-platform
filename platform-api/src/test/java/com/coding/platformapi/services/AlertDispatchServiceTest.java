package com.coding.platformapi.services;

import com.coding.common.lock.DistributedLockExecutor;
import com.coding.common.lock.DistributedLockExecutor.HeldLock;
import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.mapper.alert.RuleNotifyMapper;
import com.coding.data.models.alert.AlertDelivery;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.alert.RuleNotify;
import com.coding.data.models.k8s.AlertSource;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.notify.AlertDeliveryService;
import com.coding.platformapi.notify.AlertNotifyContextService;
import com.coding.platformapi.notify.NotificationSender;
import com.coding.platformapi.notify.NotifyContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 投递决策是这个特性里唯一"错了不会报错、只会静默少发"的地方 —— 每条用例都盯一个决策点。
 */
class AlertDispatchServiceTest {

    private NotificationChannelService channels;
    private RuleNotifyMapper bindings;
    private RuleSourceResolver resolver;
    private AlertDeliveryMapper deliveries;
    private NotificationUserService users;
    private AlertNotifyContextService notifyContext;
    private final Map<String, String> nsToTenant = new HashMap<>();
    private NotificationSender sender;
    private AlertDispatchService svc;
    private DistributedLockExecutor locks;
    private final List<Long> waits = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        channels = mock(NotificationChannelService.class);
        bindings = mock(RuleNotifyMapper.class);
        resolver = mock(RuleSourceResolver.class);
        deliveries = mock(AlertDeliveryMapper.class);
        users = mock(NotificationUserService.class);
        when(users.boundRecipientIds(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        nsToTenant.clear();
        notifyContext = mock(AlertNotifyContextService.class);
        // 租户口径由 nsToTenant 决定，与真实现（分配表）同形
        when(notifyContext.build(any(), any())).thenAnswer(inv -> {
            List<PlatformAlertEvent> events = inv.getArgument(1);
            Map<Long, String> ids = new HashMap<>();
            Map<Long, String> names = new HashMap<>();
            for (PlatformAlertEvent e : events) {
                String tid = nsToTenant.get(e.getNamespace());
                if (tid != null) {
                    ids.put(e.getId(), tid);
                    names.put(e.getId(), "租户-" + tid);
                }
            }
            return new NotifyContext("test-cluster", ids, names, Map.of());
        });
        sender = mock(NotificationSender.class);
        when(sender.type()).thenReturn("EMAIL");
        locks = mock(DistributedLockExecutor.class);
        when(locks.acquire(anyString(), any())).thenAnswer(inv -> mock(HeldLock.class));
        AlertDeliveryService delivery = new AlertDeliveryService(deliveries, locks, channels, List.of(sender)) {
            @Override
            protected void sleep(long ms) {
                waits.add(ms);
            }
        };
        svc = new AlertDispatchService(channels, bindings, resolver, users, notifyContext, delivery);
        when(deliveries.sendableIds(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        // 模拟 MyBatis 回填投递主键。投递主键和事件主键刻意使用不同值。
        when(deliveries.insertIfAbsent(any())).thenAnswer(inv -> {
            AlertDelivery row = inv.getArgument(0);
            row.setId(100L + row.getEventId());
            return 1;
        });
        when(deliveries.markSent(anyLong())).thenReturn(1);
        when(deliveries.markFailed(anyLong(), anyString(), any())).thenReturn(1);
    }

    // ---------- 夹具 ----------

    private static PlatformAlertEvent event(long id, String ns, String labels, String status) {
        PlatformAlertEvent e = new PlatformAlertEvent();
        e.setId(id);
        e.setClusterId("c1");
        e.setNamespace(ns);
        e.setAlertname("HighCPU");
        e.setStatus(status);
        e.setLabels(labels);
        return e;
    }

    private static NotificationChannel channel(String code, String tenantId, boolean enabled) {
        NotificationChannel c = new NotificationChannel();
        c.setCode(code);
        c.setName(code);
        c.setType("EMAIL");
        c.setTenantId(tenantId);
        c.setEnabled(enabled);
        return c;
    }

    private void tenantOwns(String ns, String tenantId) {
        nsToTenant.put(ns, tenantId);
    }

    private void bindingFrom(String ruleName, List<String> userIds) {
        when(resolver.resolve(eq("c1"), any(), any())).thenReturn(
                Map.of(RuleSourceResolver.key("ns", "HighCPU"), List.of(new AlertSource(ruleName, "group"))));
        RuleNotify r = new RuleNotify();
        r.setChannelCode("ops-mail");
        r.setUserIds(userIds.stream().map(u -> "\"" + u + "\"")
                .collect(Collectors.joining(",", "[", "]")));
        when(bindings.selectByRule(eq("c1"), any(), eq(ruleName))).thenReturn(r);
        when(users.emailsOf(any())).thenReturn(List.of("ops@x.com"));
    }

    // ---------- 渠道决策 ----------

    /** label 里的渠道优先（规则自己选的那条）。 */
    @Test
    void the_channel_comes_from_the_label_when_present() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(channels, Mockito.atLeastOnce()).resolveEnabled("ops-mail");
        verify(sender).send(any(), eq(List.of("ops@x.com")), any(), any());
    }

    /** 没有 label → 默认渠道（租户默认优先，其次全局 —— 由 service.defaultFor 决定）。 */
    @Test
    void without_a_label_the_default_channel_is_used() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.defaultFor("t1")).thenReturn(channel("default-mail", null, true));
        when(channels.resolveEnabled("default-mail")).thenReturn(channel("default-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{}", "firing")));

        verify(sender).send(any(), any(), any(), any());
    }

    /** label 里的 code 在库里不存在（渠道被删了）→ 回落默认，而不是不发。 */
    @Test
    void an_unknown_channel_falls_back_to_the_default() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("gone-mail")).thenReturn(null);
        when(channels.defaultFor("t1")).thenReturn(channel("default-mail", null, true));
        when(channels.resolveEnabled("default-mail")).thenReturn(channel("default-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"gone-mail\"}", "firing")));

        verify(sender).send(any(), any(), any(), any());
    }

    /**
     * 渠道**停用** = 发送时不存在：已绑定的规则也不再走它，回落默认渠道。
     * （规则编辑页的候选本来就只列启用中的；这里守的是「早就绑定了」那一半。）
     */
    @Test
    void a_disabled_channel_falls_back_to_the_default() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(null);
        when(channels.defaultFor("t1")).thenReturn(channel("default-mail", null, true));
        when(channels.resolveEnabled("default-mail")).thenReturn(channel("default-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        ArgumentCaptor<NotificationChannel> cap = ArgumentCaptor.forClass(NotificationChannel.class);
        verify(sender).send(cap.capture(), any(), any(), any());
        assertThat(cap.getValue().getCode()).isEqualTo("default-mail");
    }

    /** 规则租户 ≠ 渠道租户（且渠道非全局）→ 回落默认，不跨租户发。 */
    @Test
    void a_channel_of_another_tenant_falls_back_to_the_default() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("other-tenant-mail")).thenReturn(channel("other-tenant-mail", "t2", true));
        when(channels.defaultFor("t1")).thenReturn(channel("default-mail", null, true));
        when(channels.resolveEnabled("default-mail")).thenReturn(channel("default-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"other-tenant-mail\"}", "firing")));

        ArgumentCaptor<NotificationChannel> cap = ArgumentCaptor.forClass(NotificationChannel.class);
        verify(sender).send(cap.capture(), any(), any(), any());
        assertThat(cap.getValue().getCode()).isEqualTo("default-mail");
    }

    // ---------- 收件人 ----------

    /** 绑定表命中 → 收件人来自绑定的用户（再过滤掉没邮箱的）。 */
    @Test
    void recipients_come_from_the_binding_when_it_exists() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1", "u2"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(users).emailsOf(ArgumentMatchers.argThat(
                ids -> ids.contains("u1") && ids.contains("u2")));
        verify(users, never()).tenantAdminUserIds(anyString());
    }

    /**
     * 绑定按 {@code platform_rule} 标签找 —— 投递跑在 @Async 线程上，**没有 Authorization**，
     * 去集群反查只会拿到 401（2026-10-20 真跑验到）。标签缺了才回落到反查。
     */
    @Test
    void the_binding_is_found_from_the_platform_rule_annotation() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        RuleNotify r = new RuleNotify();
        r.setChannelCode("ops-mail");
        r.setUserIds("[\"u9\"]");
        when(bindings.selectByRule("c1", "ns", "app-rules")).thenReturn(r);
        when(users.emailsOf(any())).thenReturn(List.of("u9@x.com"));

        PlatformAlertEvent e = event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing");
        e.setAnnotations("{\"platform_rule\":\"app-rules\"}");
        svc.dispatch("c1", List.of(e));

        verify(resolver, never()).resolve(any(), any(), any());
        verify(sender).send(any(), eq(List.of("u9@x.com")), any(), any());
    }

    /** 规则改名/删除后绑定查不到 → 回落到该命名空间所属租户的管理员。 */
    @Test
    void recipients_fall_back_to_the_tenant_admin_when_the_binding_is_gone() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        when(resolver.resolve(eq("c1"), any(), any())).thenReturn(null);
        when(users.tenantAdminUserIds("t1")).thenReturn(List.of("admin1"));
        when(users.emailsOf(any())).thenReturn(List.of("admin@x.com"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(users).tenantAdminUserIds("t1");
        verify(sender).send(any(), eq(List.of("admin@x.com")), any(), any());
    }

    /**
     * 租户管理员一个能发的邮箱都没有 → **兜底到平台管理员**（不能让告警静默丢掉）。
     */
    @Test
    void recipients_fall_back_to_platform_admins() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        when(resolver.resolve(eq("c1"), any(), any())).thenReturn(null);
        when(users.tenantAdminUserIds("t1")).thenReturn(List.of("admin1"));   // 没填邮箱
        when(users.platformAdminUserIds()).thenReturn(List.of("pa1"));
        when(users.emailsOf(any())).thenAnswer(inv -> {
            Collection<String> ids = inv.getArgument(0);
            return ids.contains("pa1") ? List.of("platform@x.com") : List.of();
        });

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(sender).send(any(), eq(List.of("platform@x.com")), any(), any());
    }

    /**
     * 命名空间不属于任何租户（节点/集群级告警的常态）→ 没有租户管理员可找，
     * 直接走平台管理员。
     */
    @Test
    void a_cluster_scoped_alert_goes_to_platform_admins() throws Exception {
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        when(resolver.resolve(eq("c1"), any(), any())).thenReturn(null);
        when(users.platformAdminUserIds()).thenReturn(List.of("pa1"));
        when(users.emailsOf(any())).thenAnswer(inv -> {
            Collection<String> ids = inv.getArgument(0);
            return ids.contains("pa1") ? List.of("platform@x.com") : List.of();
        });

        svc.dispatch("c1", List.of(event(1, "kube-system", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(users, never()).tenantAdminUserIds(anyString());
        verify(sender).send(any(), eq(List.of("platform@x.com")), any(), any());
    }

    /**
     * Watchdog 是 kube-prometheus-stack 的心跳（`vector(1)` 恒 firing）：**只落库、不投递**。
     * 连投递记录都不写 —— 否则列表的「投递」列会显示一条永远失败的记录。
     */
    @Test
    void the_watchdog_alert_is_recorded_but_never_delivered() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("default-mail")).thenReturn(channel("default-mail", null, true));
        when(channels.defaultFor("t1")).thenReturn(channel("default-mail", null, true));

        PlatformAlertEvent watchdog = event(1, "monitor", "{}", "firing");
        watchdog.setAlertname("Watchdog");
        watchdog.setSeverity("none");

        svc.dispatch("c1", List.of(watchdog));

        verify(deliveries, never()).insertIfAbsent(any());
        verify(sender, never()).send(any(), any(), any(), any());
    }

    /** 一个有效收件人都没有 → 记 FAILED，**不调用发送器**（否则会"给空列表发一封"）。 */
    @Test
    void no_recipients_marks_the_delivery_failed_and_sends_nothing() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));
        when(users.emailsOf(any())).thenReturn(List.of());

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(sender, never()).send(any(), any(), any(), any());
        verify(deliveries).markFailed(any(), eq("无有效收件人"), eq(0));
    }

    /**
     * 绑定的渠道停用、且没有可用的默认渠道 → 整条不发，**也不留投递记录**。
     * 「没有可用的通知方式」是用户主动关闭告警的形态，不是故障。
     */
    @Test
    void a_disabled_bound_channel_without_a_default_sends_nothing() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(null);
        when(channels.defaultFor("t1")).thenReturn(null);
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(deliveries, never()).insertIfAbsent(any());
        verify(sender, never()).send(any(), any(), any(), any());
    }

    /** 一个通知方式都没有（没配默认）→ 不发、不记：等同用户还没开启告警。 */
    @Test
    void no_channel_at_all_sends_nothing_and_records_nothing() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.defaultFor("t1")).thenReturn(null);

        svc.dispatch("c1", List.of(event(1, "ns", "{}", "firing")));

        verify(deliveries, never()).insertIfAbsent(any());
        verify(sender, never()).send(any(), any(), any(), any());
    }

    // ---------- 去重 / 合并 / 重试 ----------

    /** 已经投递过（唯一键命中、insert 返回 0）→ 不再发。这条守的是 Alertmanager 重推。 */
    @Test
    void a_second_dispatch_of_the_same_alert_sends_nothing() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));
        Mockito.doReturn(0).when(deliveries).insertIfAbsent(any());      // 已有记录

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(sender, never()).send(any(), any(), any(), any());
        verify(deliveries, never()).markSent(any());
    }

    @Test
    void shared_channel_keeps_each_tenant_and_recipient_list_separate() throws Exception {
        tenantOwns("first", "t1");
        tenantOwns("second", "t2");
        when(channels.resolveEnabled("global")).thenReturn(channel("global", null, true));
        when(users.tenantAdminUserIds("t1")).thenReturn(List.of("u1"));
        when(users.tenantAdminUserIds("t2")).thenReturn(List.of("u2"));
        when(users.platformAdminUserIds()).thenReturn(List.of("platform"));
        when(users.emailsOf(any())).thenAnswer(inv -> inv.<Collection<String>>getArgument(0)
                .stream().map(uid -> uid + "@x.com").toList());
        PlatformAlertEvent first = event(1, "first", "{\"platform_notify\":\"global\"}", "firing");
        PlatformAlertEvent second = event(2, "second", first.getLabels(), "firing");
        PlatformAlertEvent third = event(3, "first", first.getLabels(), "firing");
        PlatformAlertEvent history = event(4, "previous", first.getLabels(), "resolved");
        RuleNotify binding = new RuleNotify();
        binding.setUserIds("[\"u3\"]");
        third.setAnnotations("{\"platform_rule\":\"custom\"}");
        history.setAnnotations(third.getAnnotations());
        when(bindings.selectByRule("c1", "first", "custom")).thenReturn(binding);
        when(bindings.selectByRule("c1", "previous", "custom")).thenReturn(binding);

        svc.dispatch("c1", List.of(first, second, third, history));

        verify(sender).send(any(), eq(List.of("u1@x.com")), eq(List.of(first)), any());
        verify(sender).send(any(), eq(List.of("u2@x.com")), eq(List.of(second)), any());
        verify(sender).send(any(), eq(List.of("u3@x.com")), eq(List.of(third)), any());
        verify(sender).send(any(), eq(List.of("platform@x.com")), eq(List.of(history)), any());
        verify(deliveries, times(4)).markSent(any());
    }

    /** 同一租户、渠道与收件人，合并成一封。 */
    @Test
    void events_on_the_same_channel_are_sent_in_one_batch() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(
                event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing"),
                event(2, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(sender, times(1)).send(any(), any(), any(), any());
        verify(deliveries, times(2)).markSent(any());
    }

    /** 三次尝试均失败时，日志与投递记录不携带 SMTP 的邮箱、主机和多行诊断信息。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void a_failing_sender_is_retried_three_times_then_marked_failed(CapturedOutput output) throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));
        doThrow(new RuntimeException("550 user@example.invalid\nhost=smtp.example.invalid"))
                .when(sender).send(any(), any(), any(), any());

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        verify(sender, times(3)).send(any(), any(), any(), any());
        assertThat(waits).containsExactly(1000L, 5000L);
        verify(deliveries).markFailed(101L, "通知发送失败，请检查通知渠道配置", 3);
        assertThat(output.getAll()).doesNotContain("user@example.invalid", "smtp.example.invalid");
        verify(deliveries, never()).markSent(any());
    }

    /** 用户仍是租户成员，但账号停用或没有邮箱时，管理员兜底以邮箱能否发送为准。 */
    @Test
    void boundAccountsWithoutUsableAddressesFallBackToTenantFirst() throws Exception {
        prepareTwoChannels();
        when(users.tenantAdminUserIds("t1")).thenReturn(List.of("t-admin"));
        when(users.platformAdminUserIds()).thenReturn(List.of("p-admin"));
        when(users.emailsOf(List.of("u1"))).thenReturn(List.of());
        when(users.emailsOf(List.of("t-admin"))).thenReturn(List.of("tenant@example.test"));
        when(users.emailsOf(List.of("p-admin"))).thenReturn(List.of("platform@example.test"));

        svc.dispatch("c1", List.of(boundEvent(1, "first", "good")));

        verify(sender).send(any(), eq(List.of("tenant@example.test")), any(), any());
        verify(users, never()).platformAdminUserIds();
    }

    /** 账号资料可保存非空的无效地址。每一级都没有单个有效邮箱时才继续兜底。 */
    @Test
    void malformedUserAndTenantMailboxesFallBackToPlatform() throws Exception {
        prepareTwoChannels();
        when(users.tenantAdminUserIds("t1")).thenReturn(List.of("t-admin"));
        when(users.platformAdminUserIds()).thenReturn(List.of("p-admin"));
        when(users.emailsOf(List.of("u1"))).thenReturn(List.of("not-a-mailbox", "invalid@@example.test"));
        when(users.emailsOf(List.of("t-admin"))).thenReturn(List.of("a@example.test,b@example.test",
                "team:a@example.test;", "a@example.test\r\nBcc: b@example.test"));
        when(users.emailsOf(List.of("p-admin"))).thenReturn(List.of("platform@example.test"));

        svc.dispatch("c1", List.of(boundEvent(1, "first", "good")));

        verify(sender).send(any(), eq(List.of("platform@example.test")), any(), any());
        verify(deliveries).markSent(101L);
    }

    /** 绑定中存在可用邮箱时，只过滤坏地址，不能扩大到管理员或影响其他接收者。 */
    @Test
    void malformedMailboxCannotBlockOtherBoundRecipients() throws Exception {
        prepareTwoChannels();
        when(users.emailsOf(List.of("u1"))).thenReturn(List.of(
                "invalid@@example.test", "ops+alert@example.test", "Alice <alice@example.test>"));

        svc.dispatch("c1", List.of(boundEvent(1, "first", "good")));

        verify(sender).send(any(), eq(List.of("Alice <alice@example.test>", "ops+alert@example.test")), any(), any());
        verify(users, never()).tenantAdminUserIds(any());
        verify(users, never()).platformAdminUserIds();
    }

    /** 同渠道一条规则读取失败，不能影响已准备的邮件、后续事件或下一个渠道。 */
    @Test
    void failedRecipientLookupOnlyFailsThatEvent() throws Exception {
        prepareTwoChannels();
        when(bindings.selectByRule("c1", "ns", "bad")).thenThrow(new IllegalStateException("binding error"));
        PlatformAlertEvent first = boundEvent(1, "first", "good");
        PlatformAlertEvent last = boundEvent(3, "first", "good");
        PlatformAlertEvent other = boundEvent(4, "second", "good");
        List<PlatformAlertEvent> events = List.of(first, boundEvent(2, "first", "bad"), last, other);

        assertThatCode(() -> svc.dispatch("c1", events)).doesNotThrowAnyException();

        verify(sender).send(any(), any(), eq(List.of(first, last)), any());
        verify(sender).send(any(), any(), eq(List.of(other)), any());
        verify(deliveries).markFailed(102L, "通知收件人查询失败", 0);
        verify(deliveries).markSent(101L);
        verify(deliveries).markSent(103L);
        verify(deliveries).markSent(104L);
    }

    /** 发送成功后只允许重试写库，后续同组和不同渠道的记录仍然逐条写回。 */
    @Test
    void sentMailIsNotRepeatedEvenIfWritingItsResultFails() throws Exception {
        prepareTwoChannels();
        when(deliveries.markSent(101L)).thenThrow(new IllegalStateException("write failed"));
        PlatformAlertEvent first = boundEvent(1, "first", "good");
        PlatformAlertEvent second = boundEvent(2, "first", "good");
        PlatformAlertEvent third = boundEvent(3, "second", "good");

        assertThatCode(() -> svc.dispatch("c1", List.of(first, second, third))).doesNotThrowAnyException();

        verify(sender, times(2)).send(any(), any(), any(), any());
        verify(sender).send(any(), any(), eq(List.of(first, second)), any());
        verify(sender).send(any(), any(), eq(List.of(third)), any());
        verify(deliveries, times(2)).markSent(101L);
        verify(deliveries).markSent(102L);
        verify(deliveries).markSent(103L);
        verify(deliveries, never()).markFailed(any(), any(), any());
    }

    /** 不能因为一条渠道配置读取失败或领取异常中止后面的健康渠道。 */
    @Test
    void selectionAndClaimFaultsAreConfinedToTheirEvents() throws Exception {
        prepareTwoChannels();
        when(channels.resolveEnabled("broken")).thenThrow(new IllegalStateException("read failed"));
        doThrow(new IllegalStateException("claim failed")).doAnswer(inv -> {
            AlertDelivery row = inv.getArgument(0);
            row.setId(100L + row.getEventId());
            return 1;
        }).when(deliveries).insertIfAbsent(any());
        PlatformAlertEvent good = boundEvent(3, "second", "good");
        List<PlatformAlertEvent> events = List.of(
                boundEvent(1, "broken", "good"), boundEvent(2, "first", "good"), good);
        assertThatCode(() -> svc.dispatch("c1", events)).doesNotThrowAnyException();
        verify(sender).send(any(), any(), eq(List.of(good)), any());
        verify(sender, times(1)).send(any(), any(), any(), any());
    }

    /** 发送前第二次检查渠道，防止已停用或已经改属其他租户的渠道继续投递。 */
    @Test
    void aChangedChannelIsSkippedBeforeClaim() throws Exception {
        prepareTwoChannels();
        when(channels.resolveEnabled("first")).thenReturn(channel("first", null, true)).thenReturn(null);
        when(channels.resolveEnabled("second")).thenReturn(channel("second", null, true))
                .thenReturn(channel("second", "other", true));
        svc.dispatch("c1", List.of(boundEvent(1, "first", "good"), boundEvent(2, "second", "good")));
        verify(deliveries, never()).insertIfAbsent(any());
        verify(sender, never()).send(any(), any(), any(), any());
    }

    /** 在获取事件锁的等待期间渠道可能被停用，恢复执行后不能沿用旧的可发送状态。 */
    @Test
    void disabledWhileWaitingForTheEventLockNeverReachesSmtp() throws Exception {
        prepareTwoChannels();
        AtomicBoolean enabled = new AtomicBoolean(true);
        when(channels.resolveEnabled("first")).thenAnswer(inv -> enabled.get() ? channel("first", null, true) : null);
        when(locks.acquire(eq("alert-delivery:1"), any())).thenAnswer(inv -> {
            enabled.set(false);
            return mock(HeldLock.class);
        });
        svc.dispatch("c1", List.of(boundEvent(1, "first", "good")));
        verify(deliveries, never()).insertIfAbsent(any());
        verify(sender, never()).send(any(), any(), any(), any());
    }

    /** 首次邮件失败后管理员停用渠道，退避结束应停止重试，不能继续使用原 SMTP 配置。 */
    @Test
    void disabledDuringRetryStopsAtTheFirstFailure() throws Exception {
        prepareTwoChannels();
        AtomicBoolean active = new AtomicBoolean(true);
        when(channels.resolveEnabled("first")).thenAnswer(inv -> active.get() ? channel("first", null, true) : null);
        Mockito.doAnswer(inv -> {
            active.set(false);
            throw new IllegalStateException("send failed");
        }).when(sender).send(any(), any(), any(), any());
        svc.dispatch("c1", List.of(boundEvent(1, "first", "good")));
        verify(sender).send(any(), any(), any(), any());
        verify(deliveries).markFailed(101L, "通知渠道已不可用，已停止重试", 1);
    }

    /** 部分事件拿不到锁或失去锁时，只有仍然持有锁的记录允许外发。 */
    @Test
    void lockFailuresAndLostOwnershipNeverSendUnprotectedEvents() throws Exception {
        prepareTwoChannels();
        when(locks.acquire(eq("alert-delivery:1"), any())).thenThrow(new IllegalStateException("unavailable"));
        doThrow(new IllegalStateException("lost")).when(locks).requireOwnership("alert-delivery:2");
        PlatformAlertEvent third = boundEvent(3, "first", "good");
        svc.dispatch("c1", List.of(boundEvent(1, "first", "good"), boundEvent(2, "first", "good"), third));
        verify(sender).send(any(), any(), eq(List.of(third)), any());
        verify(sender).send(any(), any(), any(), any());
        verify(deliveries, times(2)).insertIfAbsent(any());
        verify(deliveries).markFailed(102L, "无法确认告警状态，已停止发送", 0);
        verify(deliveries).markSent(103L);
    }

    /** 即使无法识别通知类型，也不能替未取得锁的事件领取或写入失败状态。 */
    @Test
    void unsupportedSenderOnlyRejectsLockedEvents() throws Exception {
        prepareTwoChannels();
        NotificationChannel unknown = channel("first", null, true);
        unknown.setType("UNSUPPORTED");
        when(channels.resolveEnabled("first")).thenReturn(unknown);
        when(locks.acquire(eq("alert-delivery:1"), any())).thenThrow(new IllegalStateException("busy"));

        svc.dispatch("c1", List.of(boundEvent(1, "first", "good"), boundEvent(2, "first", "good")));

        verify(deliveries).insertIfAbsent(any());
        verify(deliveries).markFailed(102L, "不支持的通知类型", 0);
        verify(sender, never()).send(any(), any(), any(), any());
    }

    /** 同一渠道的首个收件组查不到有效状态时，后面的其他收件组仍应收到通知。 */
    @Test
    void checkFailureOnlyStopsTheAffectedAudience() throws Exception {
        prepareTwoChannels();
        tenantOwns("another", "t2");
        when(users.tenantAdminUserIds("t2")).thenReturn(List.of("second"));
        when(users.emailsOf(List.of("second"))).thenReturn(List.of("second@example.test"));
        when(deliveries.sendableIds("c1", List.of(101L))).thenThrow(new IllegalStateException("db"));
        PlatformAlertEvent second = boundEvent(2, "first", "unbound");
        second.setNamespace("another");
        svc.dispatch("c1", List.of(boundEvent(1, "first", "good"), second));
        verify(deliveries).markFailed(101L, "无法确认告警状态，已停止发送", 0);
        verify(sender).send(any(), eq(List.of("second@example.test")), eq(List.of(second)), any());
        verify(deliveries).markSent(102L);
    }

    /** 中断属于任务取消，不能继续休眠、重试或清除中断标记。 */
    @Test
    void interruptStopsRetryButPreservesCancellation() throws Exception {
        prepareTwoChannels();
        doThrow(new InterruptedException("stop")).when(sender).send(any(), any(), any(), any());
        try {
            svc.dispatch("c1", List.of(boundEvent(1, "first", "good")));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(sender).send(any(), any(), any(), any());
            verify(deliveries).markFailed(101L, "通知发送已中断", 1);
            assertThat(waits).isEmpty();
        } finally {
            Thread.interrupted();
        }
    }

    /** 相同租户和命名空间一次反查多个告警，来源不唯一的一条只交给租户管理员。 */
    @Test
    void missingAnnotationsShareLookupAndAmbiguityCannotPickOneBinding() throws Exception {
        prepareTwoChannels();
        when(resolver.resolve(eq("c1"), eq("t1"), any())).thenReturn(Map.of(
                RuleSourceResolver.key("ns", "HighCPU"), List.of(new AlertSource("good", "a")),
                RuleSourceResolver.key("ns", "RAM"), List.of(new AlertSource("bad", "b"), new AlertSource("c", "c"))));
        when(users.tenantAdminUserIds("t1")).thenReturn(List.of("admin"));
        when(users.emailsOf(List.of("admin"))).thenReturn(List.of("admin@example.test"));
        PlatformAlertEvent first = event(1, "ns", "{\"platform_notify\":\"first\"}", "firing");
        PlatformAlertEvent second = event(2, "ns", first.getLabels(), "firing");
        second.setAlertname("RAM");
        svc.dispatch("c1", List.of(first, second));
        verify(resolver).resolve("c1", "t1", List.of(first, second));
        verify(bindings, never()).selectByRule("c1", "ns", "bad");
        verify(sender).send(any(), eq(List.of("ops@x.com")), eq(List.of(first)), any());
        verify(sender).send(any(), eq(List.of("admin@example.test")), eq(List.of(second)), any());
    }

    private void prepareTwoChannels() {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("first")).thenReturn(channel("first", null, true));
        when(channels.resolveEnabled("second")).thenReturn(channel("second", null, true));
        bindingFrom("good", List.of("u1"));
    }

    private static PlatformAlertEvent boundEvent(long id, String channel, String rule) {
        PlatformAlertEvent event = event(id, "ns", "{\"platform_notify\":\"" + channel + "\"}", "firing");
        event.setAnnotations("{\"platform_rule\":\"" + rule + "\"}");
        return event;
    }

    /** 发送成功 → 记 SENT。 */
    @Test
    void a_successful_send_marks_the_delivery_sent() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        svc.dispatch("c1", List.of(event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing")));

        ArgumentCaptor<AlertDelivery> cap = ArgumentCaptor.forClass(AlertDelivery.class);
        verify(deliveries).insertIfAbsent(cap.capture());
        assertThat(cap.getValue().getAlertStatus()).isEqualTo("firing");
        verify(deliveries).markSent(any());
    }

    /**
     * ⚠️ Alertmanager 的 groupBy 是 (namespace, alertname)：一个已在 firing 的组里新加入一条告警时，
     * 它会把**整组**重推过来。邮件里只能出现本次真正领取成功的那条，
     * 否则用户会反复收到把老告警又列一遍的邮件（评审 Critical #1）。
     */
    @SuppressWarnings("unchecked")
    @Test
    void only_newly_claimed_events_go_into_the_email() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));
        // 第一条领取成功，第二条已有投递记录
        Mockito.doAnswer(inv -> {
            AlertDelivery row = inv.getArgument(0);
            if (row.getEventId().equals(2L)) {
                return 0;
            }
            row.setId(101L);
            return 1;
        }).when(deliveries).insertIfAbsent(any());

        PlatformAlertEvent e1 = event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing");
        e1.setAnnotations("{\"platform_rule\":\"app-rules\"}");
        PlatformAlertEvent e2 = event(2, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing");
        e2.setAnnotations("{\"platform_rule\":\"app-rules\"}");
        svc.dispatch("c1", List.of(e1, e2));

        ArgumentCaptor<List<PlatformAlertEvent>> cap = ArgumentCaptor.forClass(List.class);
        verify(sender).send(any(), any(), cap.capture(), any());
        assertThat(cap.getValue()).hasSize(1);
        assertThat(cap.getValue().get(0).getId()).isEqualTo(1L);
    }

    /** 没有 id 的告警（id 回查失败）→ 跳过：投递记录按 event_id 去重，null 写不进去。 */
    @Test
    void events_without_an_id_are_skipped() throws Exception {
        tenantOwns("ns", "t1");
        when(channels.resolveEnabled("ops-mail")).thenReturn(channel("ops-mail", null, true));
        bindingFrom("app-rules", List.of("u1"));

        PlatformAlertEvent noId = event(1, "ns", "{\"platform_notify\":\"ops-mail\"}", "firing");
        noId.setId(null);

        svc.dispatch("c1", List.of(noId));

        verify(deliveries, never()).insertIfAbsent(any());
        verify(sender, never()).send(any(), any(), any(), any());
    }
}
