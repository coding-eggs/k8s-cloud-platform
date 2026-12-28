package com.coding.common.lock;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证加锁、回调执行和解锁的线程归属。 */
class DistributedLockExecutorTest {
    private static final String KEY = "inventory:cluster-1:tenant-a";
    private final RedissonClient redis = mock();
    private final RLock lock = mock();
    private final DistributedLockExecutor executor = new DistributedLockExecutor(redis);

    /** 多个资源同时受保护时，每个句柄只释放对应的锁。 */
    @Test
    void closesEachAcquiredResourceAfterTheSharedAction() throws Exception {
        RLock second = mock(RLock.class);
        when(redis.getLock("platform:lock:" + KEY)).thenReturn(lock);
        when(redis.getLock("platform:lock:second")).thenReturn(second);
        when(lock.tryLock(0, MILLISECONDS)).thenReturn(true);
        when(second.tryLock(0, MILLISECONDS)).thenReturn(true);
        try (DistributedLockExecutor.HeldLock firstLock = executor.acquire(KEY, Duration.ZERO);
             DistributedLockExecutor.HeldLock secondLock = executor.acquire("second", Duration.ZERO)) {
            verify(lock, never()).unlock();
            verify(second, never()).unlock();
        }
        InOrder order = inOrder(lock, second);
        order.verify(second).unlock();
        order.verify(lock).unlock();
    }

    @Test void returnsResultAndUnlocksOnTheCallingThread() throws Exception {
        when(redis.getLock("platform:lock:" + KEY)).thenReturn(lock);
        when(lock.tryLock(1_250, MILLISECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        String result = executor.withLock(KEY, Duration.ofMillis(1_250), () -> {
            executor.requireOwnership(KEY);
            return "done";
        });
        assertThat(result).isEqualTo("done");
        InOrder order = inOrder(lock);
        order.verify(lock).tryLock(1_250, MILLISECONDS);
        order.verify(lock).isHeldByCurrentThread();
        order.verify(lock).unlock();
    }

    @Test void busyImmediateAttemptSkipsActionAndUnlock() throws Exception {
        when(redis.getLock("platform:lock:" + KEY)).thenReturn(lock);
        AtomicBoolean invoked = new AtomicBoolean();
        assertThatThrownBy(() -> executor.withLock(KEY, Duration.ZERO, () -> invoked.getAndSet(true)))
                .isInstanceOfSatisfying(DistributedLockException.class,
                        e -> assertThat(e.reason()).isEqualTo(DistributedLockException.Reason.BUSY));
        assertThat(invoked.get()).isFalse();
        verify(lock).tryLock(0, MILLISECONDS);
        verify(lock, never()).unlock();
    }

    @Test void interruptedAttemptRestoresInterruptStatus() throws Exception {
        when(redis.getLock("platform:lock:" + KEY)).thenReturn(lock);
        InterruptedException interruption = new InterruptedException();
        when(lock.tryLock(30_000, MILLISECONDS)).thenThrow(interruption);
        try {
            assertThatThrownBy(() -> executor.withLock(KEY, Duration.ofSeconds(30), () -> "unexpected"))
                    .isInstanceOfSatisfying(DistributedLockException.class, e -> {
                        assertThat(e.reason()).isEqualTo(DistributedLockException.Reason.INTERRUPTED);
                        assertThat(e.getCause()).isSameAs(interruption);
                    });
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verify(lock, never()).unlock();
    }

    @Test void detectsLostOwnershipBeforeWritesAndAtUnlock() throws Exception {
        when(redis.getLock("platform:lock:" + KEY)).thenReturn(lock);
        assertThatThrownBy(() -> executor.requireOwnership(KEY)).isInstanceOfSatisfying(DistributedLockException.class,
                e -> assertThat(e.reason()).isEqualTo(DistributedLockException.Reason.LOST));
        when(lock.tryLock(0, MILLISECONDS)).thenReturn(true);
        doThrow(new IllegalMonitorStateException()).when(lock).unlock();
        assertThatThrownBy(() -> executor.withLock(KEY, Duration.ZERO, () -> "ok"))
                .isInstanceOfSatisfying(DistributedLockException.class,
                        e -> assertThat(e.reason()).isEqualTo(DistributedLockException.Reason.LOST));
    }

    @Test void keepsBusinessFailureIfUnlockAlsoFails() throws Exception {
        when(redis.getLock("platform:lock:" + KEY)).thenReturn(lock);
        when(lock.tryLock(0, MILLISECONDS)).thenReturn(true);
        IllegalStateException businessFailure = new IllegalStateException("business action failed");
        IllegalStateException unlockFailure = new IllegalStateException("Redis unavailable");
        doThrow(unlockFailure).when(lock).unlock();
        assertThatThrownBy(() -> executor.withLock(KEY, Duration.ZERO, () -> { throw businessFailure; }))
                .isSameAs(businessFailure);
        assertThat(businessFailure.getSuppressed()).containsExactly(unlockFailure);
    }

    @Test void rejectsInvalidArgumentsBeforeTouchingRedis() {
        assertThatThrownBy(() -> executor.withLock(" ", Duration.ZERO, () -> 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executor.requireOwnership(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executor.withLock(KEY, Duration.ofNanos(-1), () -> 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executor.withLock(KEY, Duration.ZERO, null)).isInstanceOf(NullPointerException.class);
        verifyNoInteractions(redis);
    }
}
