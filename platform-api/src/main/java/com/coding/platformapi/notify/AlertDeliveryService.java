package com.coding.platformapi.notify;

import com.coding.common.lock.DistributedLockExecutor;
import com.coding.common.lock.DistributedLockExecutor.HeldLock;
import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.models.alert.AlertDelivery;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.services.NotificationChannelService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;

/** 一封通知的投递边界。领取与结果写入各自提交，邮件发送和重试等待期间不占用数据库事务。 */
@Slf4j
@Service
public class AlertDeliveryService {
    private static final Duration LOCK_WAIT = Duration.ofMinutes(5);
    private static final long[] BACKOFF_MS = {1_000, 5_000};
    private static final int MAX_ATTEMPTS = BACKOFF_MS.length + 1;

    private final AlertDeliveryMapper deliveries;
    private final DistributedLockExecutor locks;
    private final NotificationChannelService channels;
    private final Map<String, NotificationSender> senders;

    /**
     * 按通知渠道类型建立发送器索引。同一类型注册多次时使用列表中最后一个实现，投递时再核对渠道是否启用。
     *
     * @param deliveries 记录投递尝试并复核事件是否仍可发送
     * @param locks 按告警事件串行化投递并校验锁的归属
     * @param channels 读取当前启用的通知渠道配置
     * @param senders 按渠道类型选择的发送实现
     */
    public AlertDeliveryService(AlertDeliveryMapper deliveries, DistributedLockExecutor locks,
                                NotificationChannelService channels, List<NotificationSender> senders) {
        this.deliveries = deliveries;
        this.locks = locks;
        this.channels = channels;
        Map<String, NotificationSender> byType = new HashMap<>();
        for (NotificationSender sender : senders) {
            byType.put(sender.type(), sender);
        }
        this.senders = Map.copyOf(byType);
    }

    /**
     * 将一次领取和事件关联，避免把重复投递或已恢复的告警写进邮件。
     *
     * @param event 进入本封通知的告警
     * @param delivery 本次插入并回填主键的待发记录
     */
    private record Pending(PlatformAlertEvent event, AlertDelivery delivery) {}

    /**
     * 同一渠道中只合并租户和收件人都相同的告警。
     *
     * @param tenantId 当前归属租户，集群事件及历史事件可以为空
     * @param recipients 去重并排序后的收件邮箱，空集合时只记录失败
     */
    public record Audience(String tenantId, List<String> recipients) {}

    /** 同一事件的触发、恢复及中断检查共享一把锁，渠道切换也不能绕开时序保护。 */
    static String lockKey(long eventId) {
        return "alert-delivery:" + eventId;
    }

    /**
     * 收件人查询异常或没有有效邮箱时，只为首次领取且状态仍有效的事件记录失败。
     *
     * @param event 无法确定收件人的事件
     * @param channel 已通过归属和启用检查的渠道
     * @param reason 平台定义的失败提示
     */
    public void reject(PlatformAlertEvent event, NotificationChannel channel, String reason) {
        // 此分支没有外部发送副作用，唯一键和条件更新可防止重复推送覆盖其他任务。
        Pending row = claim(event, channel);
        if (row != null) {
            fail(row, reason, 0);
        }
    }

    /**
     * 同一渠道、租户和收件人集合合并发送，单条领取失败不影响其他告警。
     *
     * @param clusterId 本批告警所属集群
     * @param channel 二次确认可用的渠道
     * @param audience 同一租户下已校验的收件人
     * @param events 本组待领取的告警，按推送顺序排列
     * @param context 当前推送的归属和正文信息
     */
    public void sendBatch(String clusterId, NotificationChannel channel, Audience audience,
                          List<PlatformAlertEvent> events, NotifyContext context) {
        if (audience.recipients().isEmpty()) {
            events.forEach(event -> reject(event, channel, DeliveryMessages.NO_RECIPIENT));
            return;
        }

        LinkedHashMap<Long, HeldLock> held = new LinkedHashMap<>();
        try {
            // 不同推送的顺序可能相反，按事件主键升序取锁，发送正文仍使用原始顺序。
            List<Long> ids = events.stream().map(PlatformAlertEvent::getId).distinct().sorted().toList();
            // 整封邮件共享等待预算，避免多条告警逐条累加最长等待时间。
            long deadline = System.nanoTime() + LOCK_WAIT.toNanos();
            for (Long id : ids) {
                // 逐个尝试取得事件锁，未取得的事件不会进入本批投递。
                acquire(id, deadline, held);
            }
            if (held.isEmpty()) {
                return;
            }
            // 渠道可能在等待同一事件的前一封邮件时被停用或改属其他租户。此时不领取，也不换渠道。
            NotificationChannel active = channels.resolveEnabled(channel.getCode());
            if (!NotificationChannelService.availableTo(active, audience.tenantId())) {
                return;
            }
            // 仅领取已取得锁且仍符合数据库当前状态的事件，重复推送不会进入发送器。
            List<Pending> pending = new ArrayList<>();
            events.stream().filter(event -> held.containsKey(event.getId()))
                    .map(event -> claim(event, active)).filter(row -> row != null).forEach(pending::add);
            // 使用重新核对后的渠道类型选择发送器，缺少实现时只记录投递失败。
            NotificationSender sender = active.getType() == null ? null : senders.get(active.getType());
            if (sender == null) {
                pending.forEach(row -> fail(row, DeliveryMessages.UNSUPPORTED, 0));
                return;
            }
            // 发信与写回分离，写回失败只能重试数据库操作。
            send(sender, active, audience, clusterId, pending, context);
        } catch (RuntimeException error) {
            // 同一渠道还可能有其他收件组。当前组异常后保留已领取记录，避免重新发信。
            log.warn("告警通知组处理失败，集群={}，渠道={}，异常类型={}",
                    clusterId, channel.getCode(), error.getClass().getSimpleName());
        } finally {
            // 单把锁释放失败也要继续释放同批的其他锁。
            held.reversed().forEach(this::release);
        }
    }

    private void acquire(long eventId, long deadline, Map<Long, HeldLock> held) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        try {
            Duration remaining = Duration.ofNanos(Math.max(0L, deadline - System.nanoTime()));
            // 用整批剩余的等待时间取得当前事件的锁，成功后按事件 ID 保存以便统一释放。
            held.put(eventId, locks.acquire(lockKey(eventId), remaining));
        } catch (RuntimeException error) {
            // 未取得锁不领取，保留同状态后续推送的处理机会，不允许无锁发送。
            log.warn("未取得告警投递锁，事件={}，异常类型={}", eventId, error.getClass().getSimpleName());
        }
    }

    private void release(long eventId, HeldLock lock) {
        try {
            lock.close();
        } catch (RuntimeException error) {
            log.warn("告警投递锁释放失败，事件={}，异常类型={}", eventId, error.getClass().getSimpleName());
        }
    }

    private Pending claim(PlatformAlertEvent event, NotificationChannel channel) {
        AlertDelivery row = new AlertDelivery();
        row.setEventId(event.getId());
        row.setClusterId(event.getClusterId());
        row.setChannelCode(channel.getCode());
        row.setAlertStatus(event.getStatus());
        row.setStatus("PENDING");
        row.setCreatedAt(new Date());
        try {
            // 触发在队列中已恢复时，条件插入返回零，不增加比恢复记录更新的过期投递。
            if (deliveries.insertIfAbsent(row) != 1) {
                return null;
            }
            if (row.getId() == null) {
                log.warn("告警投递未回填主键，事件={}", event.getId());
                return null;
            }
            return new Pending(event, row);
        } catch (RuntimeException error) {
            log.warn("领取告警投递失败，事件={}，异常类型={}", event.getId(), error.getClass().getSimpleName());
            return null;
        }
    }

    /** 首次发送和每次退避后都复核事件。仅发送器抛出的异常可以触发再次发送。 */
    private void send(NotificationSender sender, NotificationChannel channel, Audience audience,
                      String clusterId, List<Pending> pending, NotifyContext context) {
        int attempts = 0;
        while (!pending.isEmpty() && attempts < MAX_ATTEMPTS) {
            // 重试期间一条告警恢复时，其余告警仍可继续发送。
            retainSendable(clusterId, pending, attempts);
            if (pending.isEmpty()) {
                return;
            }
            // 重试仍须满足原渠道、租户和类型要求，不能把同名新建的渠道当作原渠道。
            if (attempts > 0) {
                channel = retryChannel(channel, audience.tenantId());
            }
            if (channel == null) {
                int completed = attempts;
                pending.forEach(row -> fail(row, DeliveryMessages.CHANNEL_CHANGED, completed));
                return;
            }
            attempts++;
            List<PlatformAlertEvent> mail = pending.stream().map(Pending::event).toList();
            try {
                sender.send(channel, audience.recipients(), mail, context);
            } catch (Exception error) {
                // SMTP 异常及其嵌套原因都可能带有地址、凭据或上游响应正文。
                log.warn("告警发送失败，渠道={}，次数={}，异常类型={}",
                        channel.getCode(), attempts, error.getClass().getSimpleName());
                backoff(attempts, error);
                continue;
            }
            // 发送器已成功，后续写入异常不能重新进入外部发送流程。
            pending.forEach(row -> writeResult(row, () -> deliveries.markSent(row.delivery().getId())));
            return;
        }
        for (Pending row : pending) {
            fail(row, DeliveryMessages.SEND_FAILED, attempts);
        }
    }

    private NotificationChannel retryChannel(NotificationChannel channel, String tenantId) {
        try {
            NotificationChannel latest = channels.resolveEnabled(channel.getCode());
            if (NotificationChannelService.availableTo(latest, tenantId)
                    && Objects.equals(channel.getId(), latest.getId()) && channel.getType().equals(latest.getType())) {
                return latest;
            }
        } catch (RuntimeException error) {
            log.warn("重试前无法确认告警渠道，渠道={}，异常类型={}", channel.getCode(), error.getClass().getSimpleName());
        }
        return null;
    }

    private void retainSendable(String clusterId, List<Pending> pending, int attempts) {
        if (Thread.currentThread().isInterrupted()) {
            pending.forEach(row -> fail(row, DeliveryMessages.INTERRUPTED, attempts));
            pending.clear();
            return;
        }
        Set<Long> current;
        try {
            // 批量核对事件和投递记录，已被其他任务终结的记录也不能再次发送。
            List<Long> ids = pending.stream().map(row -> row.delivery().getId()).toList();
            current = new HashSet<>(deliveries.sendableIds(clusterId, ids));
        } catch (RuntimeException error) {
            log.warn("告警状态复核失败，集群={}，异常类型={}", clusterId, error.getClass().getSimpleName());
            pending.forEach(row -> fail(row, DeliveryMessages.CHECK_FAILED, attempts));
            pending.clear();
            return;
        }
        pending.removeIf(row -> {
            if (!current.contains(row.delivery().getId())) {
                fail(row, DeliveryMessages.SUPERSEDED, attempts);
                return true;
            }
            // 取得锁后可能发生连接中断，实际发送前再次检查本线程所有权。
            return !owns(row, attempts);
        });
    }

    private boolean owns(Pending row, int attempts) {
        try {
            // 按待投递记录中的事件 ID 复核锁归属，失锁时记为校验失败。
            locks.requireOwnership(lockKey(row.event().getId()));
            return true;
        } catch (RuntimeException error) {
            log.warn("告警投递锁失效，事件={}，异常类型={}", row.event().getId(), error.getClass().getSimpleName());
            fail(row, DeliveryMessages.CHECK_FAILED, attempts);
            return false;
        }
    }

    private void backoff(int attempts, Exception error) {
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        if (attempts < MAX_ATTEMPTS && !Thread.currentThread().isInterrupted()) {
            sleep(BACKOFF_MS[attempts - 1]);
        }
    }

    /** 退避中断后停止发送，保留取消标记交由执行器处理。 */
    protected void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void fail(Pending row, String reason, int attempts) {
        writeResult(row, () -> deliveries.markFailed(row.delivery().getId(), reason, attempts));
    }

    /** 短暂写入故障只补写一次。已提交但回执丢失时，再次更新会因终态保护返回零。 */
    private void writeResult(Pending row, IntSupplier update) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            int updated;
            try {
                updated = update.getAsInt();
            } catch (RuntimeException error) {
                log.warn("投递结果写入失败，投递={}，次数={}，异常类型={}",
                        row.delivery().getId(), attempt, error.getClass().getSimpleName());
                continue;
            }
            if (updated != 1) {
                log.warn("投递记录已非待发或不存在，投递={}", row.delivery().getId());
            }
            return;
        }
    }
}
