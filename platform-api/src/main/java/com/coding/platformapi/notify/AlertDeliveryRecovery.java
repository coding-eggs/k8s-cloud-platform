package com.coding.platformapi.notify;

import com.coding.common.lock.DistributedLockException;
import com.coding.common.lock.DistributedLockExecutor;
import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.models.alert.AlertDelivery;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 恢复失去执行者的待发记录。中断发生在发送前还是写回前无法确定，保留唯一键且不自动补发。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlertDeliveryRecovery implements ApplicationRunner {

    static final Duration STALE_AFTER = Duration.ofMinutes(5);
    private static final int PAGE_SIZE = 100;

    private final AlertDeliveryMapper deliveries;
    private final DistributedLockExecutor locks;

    /** 启动时尽早检查超过宽限期的待发记录，检查失败不阻止应用启动。 */
    @Override
    public void run(ApplicationArguments args) {
        sweep();
    }

    /** 快速重启时有些记录仍在五分钟宽限期内，后续每分钟重新确认。 */
    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    void sweep() {
        Date before = Date.from(Instant.now().minus(STALE_AFTER));
        long cursor = 0L;
        try {
            // 活跃记录即使仍未完成也要越过，避免它们始终占住第一页。
            List<AlertDelivery> rows;
            do {
                rows = deliveries.stalePending(before, cursor, PAGE_SIZE);
                rows.forEach(row -> recover(row, before));
                cursor = rows.isEmpty() ? cursor : rows.getLast().getId();
            } while (rows.size() == PAGE_SIZE);
        } catch (RuntimeException error) {
            log.warn("告警投递检查中断，下轮重查，异常类型={}", error.getClass().getSimpleName());
        }
    }

    /** 不等待其他实例正在发送的事件。拿锁后 SQL 再核对状态及原截止时间，防止覆盖刚写回的终态。 */
    private void recover(AlertDelivery row, Date before) {
        // 发送和恢复以事件 ID 共用同一把锁，同一事件的各条投递记录都受它保护。
        String key = AlertDeliveryService.lockKey(row.getEventId());
        try {
            int updated = locks.withLock(key, Duration.ZERO, () -> {
                // 写入未知状态前再次核对锁归属，更新条件还会排除已完成的投递。
                locks.requireOwnership(key);
                return deliveries.markUnknown(row.getId(), before, DeliveryMessages.UNKNOWN);
            });
            if (updated == 1) {
                log.warn("告警投递结果未知，投递={}，事件={}", row.getId(), row.getEventId());
            }
        } catch (DistributedLockException error) {
            // 仍有发送者持锁时只跳过当前记录，连接或线程异常交给本轮扫描统一处理。
            if (error.reason() != DistributedLockException.Reason.BUSY) {
                throw error;
            }
        }
    }
}
