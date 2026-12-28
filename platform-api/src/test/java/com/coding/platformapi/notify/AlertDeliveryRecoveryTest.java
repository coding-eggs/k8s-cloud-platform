package com.coding.platformapi.notify;

import com.coding.common.lock.DistributedLockExecutor;
import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.models.alert.AlertDelivery;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证周期清理的宽限期、分页及活跃任务保护。 */
class AlertDeliveryRecoveryTest {

    private final AlertDeliveryMapper mapper = mock(AlertDeliveryMapper.class);
    private final RedissonClient redis = mock(RedissonClient.class);
    private final AlertDeliveryRecovery recovery = new AlertDeliveryRecovery(mapper, new DistributedLockExecutor(redis));

    @Test
    void periodicCheckUsesTheSameCutoffAndSkipsInFlightEvents() throws Exception {
        RLock busy = mock(RLock.class);
        RLock free = mock(RLock.class);
        when(redis.getLock("platform:lock:alert-delivery:20")).thenReturn(busy);
        when(redis.getLock("platform:lock:alert-delivery:21")).thenReturn(free);
        when(free.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(free.isHeldByCurrentThread()).thenReturn(true);
        when(mapper.stalePending(any(), eq(0L), anyInt())).thenReturn(List.of(row(10L), row(11L)));

        recovery.sweep();

        ArgumentCaptor<Date> before = ArgumentCaptor.forClass(Date.class);
        verify(mapper).stalePending(before.capture(), eq(0L), anyInt());
        long ageMs = System.currentTimeMillis() - before.getValue().getTime();
        assertThat(ageMs).isBetween(300_000L, 310_000L);
        verify(mapper).markUnknown(11L, before.getValue(), "投递结果未知，请核实是否已收到通知");
        verify(mapper, never()).markUnknown(eq(10L), any(), any());
        verify(free).unlock();
        verify(busy, never()).unlock();
    }

    /** 整页都在发送时，游标也必须前进，否则后续页永久得不到检查。 */
    @Test
    void busyFirstPageDoesNotBlockNextPage() {
        RLock busy = mock(RLock.class);
        when(redis.getLock(anyString())).thenReturn(busy);
        List<AlertDelivery> first = LongStream.rangeClosed(1, 100).mapToObj(this::row).toList();
        when(mapper.stalePending(any(), eq(0L), eq(100))).thenReturn(first);
        recovery.sweep();
        verify(mapper).stalePending(any(), eq(100L), eq(100));
        verify(mapper, never()).markUnknown(anyLong(), any(), any());
    }

    /** 启动检查失败不阻止应用启动，下次定时检查仍能执行。 */
    @Test
    void a_database_failure_is_swallowed() {
        doThrow(new RuntimeException("db down")).doReturn(List.of()).when(mapper)
                .stalePending(any(), anyLong(), anyInt());
        recovery.run(null);
        recovery.sweep();
        verify(mapper, times(2)).stalePending(any(), eq(0L), anyInt());
    }

    private AlertDelivery row(long id) {
        AlertDelivery row = new AlertDelivery();
        row.setId(id);
        row.setEventId(id + 10);
        return row;
    }
}
