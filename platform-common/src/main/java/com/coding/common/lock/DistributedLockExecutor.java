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

    /**
     * 绑定分布式锁客户端，实际取锁时统一为业务键添加 {@code platform:lock:} 前缀。
     *
     * @param redis 用于获取和检查业务锁的 Redisson 客户端
     * @throws NullPointerException 未提供客户端
     */
    public DistributedLockExecutor(RedissonClient redis) {
        this.redis = Objects.requireNonNull(redis, "redis");
    }

    /** 在指定分布式锁的保护下执行回调。 */
    public <T> T withLock(String key, Duration waitTime, Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        // 回调和解锁同时失败时，保留业务异常并附上解锁异常。
        try (HeldLock ignored = acquire(key, waitTime)) {
            return action.get();
        }
    }

    /**
     * 分批取得资源锁。需要同时保护多项资源时，调用方应按固定顺序获取，在同一线程逐个释放。
     *
     * @param key 业务资源的相对键
     * @param waitTime 等待上限，零表示立即尝试
     * @return 当前线程持有的锁，调用方负责关闭
     * @throws DistributedLockException 等待超时或被中断
     */
    public HeldLock acquire(String key, Duration waitTime) {
        Objects.requireNonNull(waitTime, "waitTime");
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
        return () -> unlock(lock, key);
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
    public interface HeldLock extends AutoCloseable {
        /**
         * 由取得锁的线程释放一次。
         * @throws DistributedLockException 锁已失去所有权
         */
        @Override
        void close();
    }
}
