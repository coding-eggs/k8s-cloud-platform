package com.coding.platformapi.services;

import com.coding.common.lock.DistributedLockExecutor;
import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.mapper.alert.RuleNotifyMapper;
import com.coding.data.models.alert.AlertDelivery;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.notify.AlertDeliveryRecovery;
import com.coding.platformapi.notify.AlertDeliveryService;
import com.coding.platformapi.notify.AlertNotifyContextService;
import com.coding.platformapi.notify.NotificationSender;
import com.coding.platformapi.notify.NotifyContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实投递 XML 配合受控的发送器和互斥锁，分别复现排队、发送中、退避和重启后的交错。 */
class AlertDeliveryConcurrencyTest {
    private final NotificationChannelService channels = mock(NotificationChannelService.class);
    private final NotificationUserService users = mock(NotificationUserService.class);
    private final AlertNotifyContextService context = mock(AlertNotifyContextService.class);
    private final NotificationSender sender = mock(NotificationSender.class);
    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, ReentrantLock> resources = new ConcurrentHashMap<>();
    private final CountDownLatch contended = new CountDownLatch(1);
    private JdbcTemplate db;
    private AlertDeliveryMapper deliveries;

    @BeforeEach
    void setup() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("create table platform_alert_event(id bigint primary key, cluster_id varchar, status varchar)");
        db.execute("""
                create table platform_alert_delivery(
                  id bigint auto_increment primary key, event_id bigint not null, channel_code varchar not null,
                  alert_status varchar not null, status varchar not null, attempts int, last_error varchar,
                  created_at timestamp(3), sent_at timestamp(3), unique(event_id, channel_code, alert_status))
                """);
        db.update("insert into platform_alert_event values (1, 'c1', 'firing'), (2, 'c1', 'firing')");
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/alert/AlertDeliveryMapper.xml"));
        deliveries = new SqlSessionTemplate(factory.getObject()).getMapper(AlertDeliveryMapper.class);

        NotificationChannel channel = new NotificationChannel();
        channel.setType("EMAIL");
        channel.setCode("mail");
        when(channels.defaultFor(null)).thenReturn(channel);
        when(channels.resolveEnabled("mail")).thenReturn(channel);
        when(users.platformAdminUserIds()).thenReturn(List.of("admin"));
        when(users.emailsOf(List.of("admin"))).thenReturn(List.of("admin@example.test"));
        when(context.build(anyString(), any())).thenReturn(NotifyContext.EMPTY);
        when(sender.type()).thenReturn("EMAIL");
        doAnswer(inv -> {
            recordMail(inv.getArgument(2));
            return null;
        }).when(sender).send(any(), any(), any(), any());
    }

    /** 两个分发实例分别取得独立的客户端，同名事件共享互斥资源。 */
    private DistributedLockExecutor locks() throws Exception {
        RedissonClient redis = mock(RedissonClient.class);
        when(redis.getLock(anyString())).thenAnswer(inv -> {
            ReentrantLock mutex = resources.computeIfAbsent(inv.getArgument(0), key -> new ReentrantLock());
            RLock lock = mock(RLock.class);
            when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenAnswer(attempt -> {
                long millis = attempt.getArgument(0);
                if (millis > 0 && mutex.isLocked() && !mutex.isHeldByCurrentThread()) {
                    contended.countDown();
                }
                return mutex.tryLock(Math.min(millis, 5000L), TimeUnit.MILLISECONDS);
            });
            when(lock.isHeldByCurrentThread()).thenAnswer(check -> mutex.isHeldByCurrentThread());
            doAnswer(unlock -> {
                mutex.unlock();
                return null;
            }).when(lock).unlock();
            return lock;
        });
        return new DistributedLockExecutor(redis);
    }

    private AlertDispatchService dispatcher() throws Exception {
        AlertDeliveryService delivery = new AlertDeliveryService(deliveries, locks(), channels, List.of(sender)) {
            @Override
            protected void sleep(long ms) {
                // 由测试控制状态变化，不实际等待退避时间。
            }
        };
        return new AlertDispatchService(channels, mock(RuleNotifyMapper.class), mock(RuleSourceResolver.class),
                users, context, delivery);
    }

    private void recordMail(List<PlatformAlertEvent> events) {
        sent.add(events.stream().map(e -> e.getId() + "/" + e.getStatus()).toList().toString());
    }

    private static PlatformAlertEvent event(long id, String status) {
        PlatformAlertEvent alert = new PlatformAlertEvent();
        alert.setId(id);
        alert.setClusterId("c1");
        alert.setAlertname("CPU");
        alert.setStatus(status);
        alert.setAnnotations("{\"platform_rule\":\"r\"}");
        return alert;
    }

    private void resolveFirst() {
        db.update("update platform_alert_event set status = 'resolved' where id = 1");
    }

    private List<String> statuses() {
        return db.queryForList("select status from platform_alert_delivery order by id", String.class);
    }

    /** 慢任务取回上下文前，后来的恢复已经投递。旧任务中另一条告警仍要发。 */
    @Test
    void aQueuedTriggerCannotFollowAnAlreadySentRecovery() throws Exception {
        AlertDispatchService first = dispatcher();
        AlertDispatchService next = dispatcher();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        when(context.build(any(), any())).thenAnswer(inv -> {
            List<PlatformAlertEvent> batch = inv.getArgument(1);
            if (batch.size() == 2) {
                started.countDown();
                assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return NotifyContext.EMPTY;
        });
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> slow = workers.submit(() -> first.dispatch("c1", List.of(event(1, "firing"), event(2, "firing"))));
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                resolveFirst();
                next.dispatch("c1", List.of(event(1, "resolved")));
            } finally {
                resume.countDown();
            }
            slow.get(5, TimeUnit.SECONDS);
        }
        next.dispatch("c1", List.of(event(1, "resolved")));
        assertThat(sent).containsExactly("[1/resolved]", "[2/firing]");
        assertThat(statuses()).containsExactly("SENT", "SENT");
    }

    /** 同一事件的恢复不能越过正在发送的触发，另一个事件仍可并行发送。 */
    @Test
    void inFlightMailIsProtectedFromRecoveryAndCleanup() throws Exception {
        AlertDispatchService first = dispatcher();
        AlertDispatchService next = dispatcher();
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(inv -> {
            List<PlatformAlertEvent> events = inv.getArgument(2);
            PlatformAlertEvent alert = events.getFirst();
            if (alert.getId().equals(1L) && "firing".equals(alert.getStatus())) {
                sending.countDown();
                assertThat(finish.await(8, TimeUnit.SECONDS)).isTrue();
            }
            recordMail(events);
            return null;
        }).when(sender).send(any(), any(), any(), any());

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> trigger = workers.submit(() -> first.dispatch("c1", List.of(event(1, "firing"))));
            Future<?> recovery;
            try {
                assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();
                db.update("update platform_alert_delivery set created_at = ?", new Date(1));
                new AlertDeliveryRecovery(deliveries, locks()).run(null);
                assertThat(statuses()).containsExactly("PENDING");
                resolveFirst();
                recovery = workers.submit(() -> next.dispatch("c1", List.of(event(1, "resolved"))));
                assertThat(contended.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(recovery.isDone()).isFalse();
                next.dispatch("c1", List.of(event(2, "firing")));
                assertThat(sent).containsExactly("[2/firing]");
            } finally {
                finish.countDown();
            }
            trigger.get(5, TimeUnit.SECONDS);
            recovery.get(5, TimeUnit.SECONDS);
        }
        assertThat(sent).containsExactly("[2/firing]", "[1/firing]", "[1/resolved]");
        assertThat(statuses()).containsExactly("SENT", "SENT", "SENT");
        assertThat(resources.values()).allMatch(mutex -> !mutex.isLocked());
    }

    /** 首次发送失败后其中一条已经恢复，第二次发送应剔除这条过期的触发。 */
    @Test
    void retriesExcludeNewlyResolvedTriggers() throws Exception {
        doAnswer(inv -> {
            recordMail(inv.getArgument(2));
            if (sent.size() == 1) {
                resolveFirst();
                throw new IllegalStateException("SMTP");
            }
            return null;
        }).when(sender).send(any(), any(), any(), any());
        dispatcher().dispatch("c1", List.of(event(1, "firing"), event(2, "firing")));
        assertThat(sent).containsExactly("[1/firing, 2/firing]", "[2/firing]");
        assertThat(statuses()).containsExactly("FAILED", "SENT");
    }

    /** 快速重启后，宽限期内的行留待下一轮检查。已发送行和仍在途的行均不能被覆盖。 */
    @Test
    void staleOnlyAfterTheNextSweepAndNeverResent() throws Exception {
        AlertDeliveryRecovery recovery = new AlertDeliveryRecovery(deliveries, locks());
        db.update("""
                insert into platform_alert_delivery(event_id, channel_code, alert_status, status, created_at)
                values (1, 'mail', 'firing', 'PENDING', current_timestamp), (2, 'mail', 'firing', 'SENT', ?)
                """, new Date(1));
        recovery.run(null);
        assertThat(statuses()).containsExactly("PENDING", "SENT");
        db.update("update platform_alert_delivery set created_at = ? where event_id = 1", new Date(1));
        recovery.run(null);
        assertThat(statuses()).containsExactly("UNKNOWN", "SENT");
        assertThat(deliveries.markSent(1L)).isZero();
        assertThat(deliveries.markFailed(2L, "late", 1)).isZero();
        dispatcher().dispatch("c1", List.of(event(1, "firing")));
        assertThat(sent).isEmpty();
    }

    /** 直接执行真实绑定 SQL，核对集群条件、终态、去重键以及空集合的查询范围。 */
    @Test
    void onlyCurrentClaimedRowsCanBeSentOrFinalized() {
        AlertDelivery delivery = new AlertDelivery();
        delivery.setEventId(1L);
        delivery.setChannelCode("mail");
        delivery.setStatus("PENDING");
        delivery.setAlertStatus("firing");
        delivery.setCreatedAt(new Date());
        delivery.setClusterId("other");
        assertThat(deliveries.insertIfAbsent(delivery)).isZero();
        delivery.setClusterId("c1");
        assertThat(deliveries.insertIfAbsent(delivery)).isOne();
        Long id = delivery.getId();
        assertThat(id).isNotNull();
        assertThat(deliveries.insertIfAbsent(delivery)).isZero();
        assertThat(deliveries.sendableIds("other", List.of(id))).isEmpty();
        assertThat(deliveries.sendableIds("c1", List.of())).isEmpty();
        assertThat(deliveries.sendableIds("c1", List.of(id))).containsExactly(id);
        assertThat(deliveries.markUnknown(id, new Date(0), "unknown")).isZero();
        assertThat(deliveries.markSent(id)).isOne();
        assertThat(deliveries.sendableIds("c1", List.of(id))).isEmpty();
        assertThat(deliveries.markUnknown(id, new Date(System.currentTimeMillis() + 1000), "unknown")).isZero();
        resolveFirst();
        delivery.setChannelCode("second");
        assertThat(deliveries.insertIfAbsent(delivery)).isZero();
        delivery.setChannelCode("mail");
        delivery.setAlertStatus("resolved");
        assertThat(deliveries.insertIfAbsent(delivery)).isOne();
        assertThat(deliveries.markFailed(delivery.getId(), "failed", 3)).isOne();
        assertThat(deliveries.markSent(delivery.getId())).isZero();
        assertThat(statuses()).containsExactly("SENT", "FAILED");
    }
}
