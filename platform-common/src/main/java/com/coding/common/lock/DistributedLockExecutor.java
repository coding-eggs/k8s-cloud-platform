package com.coding.common.lock;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 在当前线程执行临界区；调用方用相对键标识业务资源，例如 harbor-project:集群:项目。 */
public class DistributedLockExecutor {
    private final RedissonClient redis;

    public DistributedLockExecutor(RedissonClient redis) {
        this.redis = Objects.requireNonNull(redis, "redis");
    }

    /** 在指定分布式锁的保护下执行回调。 */
    public <T> T withLock(String key, Duration waitTime, Supplier<T> action) {
        Objects.requireNonNull(waitTime, "waitTime");
        Objects.requireNonNull(action, "action");
        if (waitTime.isNegative()) {
            throw new IllegalArgumentException("waitTime must be non-negative");
        }
        RLock lock = lockFor(key);
        try {
            // 仅指定获取锁的等待时间，持锁期间由 Redisson watchdog 续租。
            if (!lock.tryLock(TimeUnit.MILLISECONDS.convert(waitTime), TimeUnit.MILLISECONDS)) {
                throw new DistributedLockException(DistributedLockException.Reason.BUSY, key, null);
            }
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
            throw new DistributedLockException(DistributedLockException.Reason.INTERRUPTED, key, e);
        }
        // try-with-resources 会在业务和解锁同时抛错时保留业务异常，并附上解锁异常。
        try (HeldLock ignored = () -> unlock(lock, key)) {
            return action.get();
        }
    }

    /** 确认当前线程仍持有锁，防止失去所有权后继续受保护操作。 */
    public void requireOwnership(String key) {
        // 回调执行期间锁可能已经失效，继续操作前必须重新确认当前线程仍是持有方。
        if (!lockFor(key).isHeldByCurrentThread()) {
            throw new DistributedLockException(DistributedLockException.Reason.LOST, key, null);
        }
    }

    private RLock lockFor(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("lock key must not be blank");
        }
        return redis.getLock("platform:lock:" + key);
    }

    private static void unlock(RLock lock, String key) {
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException e) {
            throw new DistributedLockException(DistributedLockException.Reason.LOST, key, e);
        }
    }

    /** 表示当前操作已取得的锁。 */
    @FunctionalInterface
    private interface HeldLock extends AutoCloseable {
        /** 释放当前持有的分布式锁。 */
        @Override
        void close();
    }
}
