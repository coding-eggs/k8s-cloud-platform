package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.connection.ReactiveSubscription.ChannelMessage;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.support.NoOpTaskScheduler;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 在 Spring 容器里触发真实的订阅与定时回调，只替换 Redis、数据访问和 MVC 的外部依赖。 */
@ExtendWith(OutputCaptureExtension.class)
class PermissionRuleSyncTest {

    private static final String CHANNEL = PermissionRegistry.RELOAD_CHANNEL + ":platform-api";
    private static final String PRIVATE_TEXT = "private-redis-error";
    private static final String PATH = "/tenant/overview";

    @EnableScheduling
    static class Scheduling {}

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final PlatformPermissionMapper mapper = mock();
    private final StringRedisTemplate redis = mock();
    private final ReactiveStringRedisTemplate subscriber = mock();
    private final Sinks.Many<ChannelMessage<String, String>> messages = Sinks.many().multicast().onBackpressureBuffer();
    private PermissionRegistry registry;

    private void start(Flux<ChannelMessage<String, String>> stream) {
        doReturn(stream).when(subscriber).listenToChannel(CHANNEL);
        when(mapper.selectAllActive()).thenReturn(List.of(rule("tenant:old")));
        RequestMappingHandlerMapping mappings = mock();
        when(mappings.getHandlerMethods()).thenReturn(Map.of(
                RequestMappingInfo.paths(PATH).methods(RequestMethod.POST).build(), mock(HandlerMethod.class)));
        context.registerBean(PlatformPermissionMapper.class, () -> mapper);
        context.registerBean(StringRedisTemplate.class, () -> redis);
        context.registerBean(ReactiveStringRedisTemplate.class, () -> subscriber);
        context.registerBean(RequestMappingHandlerMapping.class, () -> mappings);
        context.register(PermissionRegistryFactory.class, PermissionRuleReloader.class,
                PermissionRuleNotifications.class, Scheduling.class, NoOpTaskScheduler.class);
        context.refresh();
        registry = context.getBean(PermissionRegistry.class);
        assertThat(codes()).containsExactly("tenant:old");
        clearInvocations(mapper, redis);
    }

    @AfterEach
    void close() {
        context.close();
    }

    private static PlatformPermission rule(String code) {
        PlatformPermission row = new PlatformPermission();
        row.setService(PlatformServices.API);
        row.setDomain("API");
        row.setAction("POST");
        row.setResource(PATH);
        row.setCode(code);
        return row;
    }

    private Set<String> codes() {
        return registry.requiredCodes(PlatformServices.API, "POST", PATH).orElseThrow();
    }

    private FixedDelayTask scheduled() {
        Set<ScheduledTask> tasks = context.getBean(ScheduledTaskHolder.class).getScheduledTasks();
        assertThat(tasks).hasSize(1);
        return (FixedDelayTask) tasks.iterator().next().getTask();
    }

    private void send(String message) {
        assertThat(messages.tryEmitNext(new ChannelMessage<>(CHANNEL, message))).isEqualTo(Sinks.EmitResult.OK);
    }

    /** 清理旧准入规则后，租户和集群终端不应继续触发未匹配告警，真正的废弃路径仍需提示。 */
    @Test
    void reloadCountsRetiredApiButNotWebSocketTerminals(CapturedOutput output) {
        start(messages.asFlux());
        List<PlatformPermission> active = new ArrayList<>(List.of(rule("tenant:new")));
        for (PodTerminalRoute route : PodTerminalRoute.values()) {
            PlatformPermission terminal = rule(route.permission());
            terminal.setAction("GET");
            terminal.setResource(route.path());
            active.add(terminal);
        }
        when(mapper.selectAllActive()).thenReturn(active);
        PermissionRuleReloader reloader = context.getBean(PermissionRuleReloader.class);
        reloader.reload();
        assertThat(codes()).containsExactly("tenant:new");
        assertThat(output.getAll()).doesNotContain("条 API 权限规则未匹配到已注册端点");

        PlatformPermission retired = rule("platform:cluster:manage");
        retired.setResource("/cluster/gpu-quotas/enable-admission");
        active.add(retired);
        reloader.reload();
        assertThat(output.getAll()).contains("有 1 条 API 权限规则未匹配到已注册端点");
    }

    /** 丢失广播时，未通过端点校验或查询失败均保留旧表，下次成功只安装本服务的 API 行。 */
    @Test
    void scheduledRefreshSurvivesMissingCoverageAndDatabaseOutage(CapturedOutput output) {
        start(messages.asFlux());
        FixedDelayTask task = scheduled();
        assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(1));
        assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(1));
        PlatformPermission foreign = rule("platform:foreign");
        foreign.setService("platform-auth");
        PlatformPermission page = rule("tenant:page");
        page.setDomain("Page");
        doReturn(List.of(foreign, page))
                .doThrow(new IllegalStateException(PRIVATE_TEXT))
                .doReturn(List.of(foreign, page, rule("tenant:new")))
                .when(mapper).selectAllActive();
        task.getRunnable().run();
        assertThat(codes()).containsExactly("tenant:old");
        task.getRunnable().run();
        assertThat(codes()).containsExactly("tenant:old");
        task.getRunnable().run();
        assertThat(codes()).containsExactly("tenant:new");
        assertThat(registry.rules()).hasSize(1);
        verify(mapper, times(3)).selectAllActive();
        verifyNoInteractions(redis);
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
    }

    /** 周期可配置，启动时已有快照，不重复立即刷新。 */
    @Test
    void configurableIntervalAlsoControlsInitialDelay() {
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context, "platform.permissions.reload-interval=15s");
        start(messages.asFlux());
        assertThat(scheduled().getIntervalDuration()).isEqualTo(Duration.ofSeconds(15));
        assertThat(scheduled().getInitialDelayDuration()).isEqualTo(Duration.ofSeconds(15));
        verifyNoInteractions(mapper, redis);
    }

    /** 消息只触发读库，不能信任消息体中的权限码，单次读失败也不能终止订阅。 */
    @Test
    void peerSignalsReloadFromDatabaseWithoutRepublishingAndDisposeOnShutdown(CapturedOutput output) {
        start(messages.asFlux());
        assertThat(messages.currentSubscriberCount()).isOne();
        doReturn(List.of(rule("tenant:second"))).doThrow(new IllegalStateException(PRIVATE_TEXT))
                .doReturn(List.of(rule("tenant:third"))).when(mapper).selectAllActive();
        send("tenant:untrusted");
        await().untilAsserted(() -> assertThat(codes()).containsExactly("tenant:second"));
        send("next");
        await().untilAsserted(() -> verify(mapper, times(2)).selectAllActive());
        assertThat(codes()).containsExactly("tenant:second");
        send("last");
        await().untilAsserted(() -> assertThat(codes()).containsExactly("tenant:third"));
        verifyNoInteractions(redis);
        verify(subscriber).listenToChannel(CHANNEL);
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
        context.close();
        assertThat(messages.currentSubscriberCount()).isZero();
    }

    /** 读库期间的多次通知只需再读一次。自己的广播回声不能覆盖排队中的同伴通知。 */
    @Test
    void burstOfPeerSignalsSurvivesOwnEcho() throws Exception {
        start(messages.asFlux());
        when(redis.convertAndSend(anyString(), anyString())).thenReturn(1L);
        assertThat(context.getBean(PermissionRuleNotifications.class).publish()).isTrue();
        ArgumentCaptor<String> sender = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(eq(CHANNEL), sender.capture());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        delayFirstRead(reading, release);
        try {
            send("peer-a");
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            send("peer-b");
            send("peer-c");
            send(sender.getValue());
        } finally {
            release.countDown();
        }
        await().untilAsserted(() -> assertThat(codes()).containsExactly("tenant:latest"));
        verify(mapper, times(2)).selectAllActive();
        verify(redis, times(2)).convertAndSend(anyString(), anyString());
    }

    /** 先开始的手动刷新阻塞时，后来的定时刷新不能先读新表再被旧结果覆盖。 */
    @Test
    void slowManualQueryCannotOverwriteNewerPeriodicRules() throws Exception {
        start(messages.asFlux());
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch scheduledStarted = new CountDownLatch(1);
        delayFirstRead(reading, release);
        PermissionRuleReloader reloader = context.getBean(PermissionRuleReloader.class);
        Runnable periodic = scheduled().getRunnable();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> manual = pool.submit(reloader::reload);
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> next = pool.submit(() -> {
                scheduledStarted.countDown();
                periodic.run();
            });
            try {
                assertThat(scheduledStarted.await(5, TimeUnit.SECONDS)).isTrue();
                await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(2))
                        .untilAsserted(() -> verify(mapper).selectAllActive());
                assertThat(codes()).containsExactly("tenant:old");
            } finally {
                release.countDown();
            }
            manual.get(5, TimeUnit.SECONDS);
            next.get(5, TimeUnit.SECONDS);
        }
        assertThat(codes()).containsExactly("tenant:latest");
        verify(mapper, times(2)).selectAllActive();
        verifyNoInteractions(redis);
    }

    private void delayFirstRead(CountDownLatch reading, CountDownLatch release) {
        doAnswer(invocation -> {
            reading.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return List.of(rule("tenant:intermediate"));
        }).doReturn(List.of(rule("tenant:latest"))).when(mapper).selectAllActive();
    }

    /** Redis 启动时不可用、后续流断开都应重新订阅，期间定时读库继续可用。 */
    @Test
    void subscriptionRecoversFromErrorAndCompletion(CapturedOutput output) {
        AtomicInteger attempts = new AtomicInteger();
        start(Flux.defer(() -> switch (attempts.incrementAndGet()) {
            case 1 -> Flux.error(new IllegalStateException(PRIVATE_TEXT));
            case 2 -> Flux.empty();
            default -> messages.asFlux();
        }));
        doReturn(List.of(rule("tenant:periodic"))).doReturn(List.of(rule("tenant:peer")))
                .when(mapper).selectAllActive();
        scheduled().getRunnable().run();
        assertThat(codes()).containsExactly("tenant:periodic");
        await().atMost(Duration.ofSeconds(12)).until(() -> messages.currentSubscriberCount() == 1);
        send("after-reconnect");
        await().untilAsserted(() -> assertThat(codes()).containsExactly("tenant:peer"));
        assertThat(attempts).hasValue(3);
        verifyNoInteractions(redis);
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
    }
}
