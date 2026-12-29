package com.coding.common.lock;

/** 获取分布式锁或校验持锁状态时的失败原因。 */
public final class DistributedLockException extends RuntimeException {
    /** 区分未获得锁、等待中断和已失去锁的所有权。 */
    public enum Reason {
        /** 在等待期限内未取得锁，包括立即尝试但未成功。 */
        BUSY,
        /** 等待获取锁时线程被中断，抛出异常前已恢复线程中断标记。 */
        INTERRUPTED,
        /** 执行中复核或释放锁时发现当前线程已失去锁的所有权。 */
        LOST
    }

    private final Reason reason;

    DistributedLockException(Reason reason, String key, Throwable cause) {
        super("Distributed lock " + key + ": " + reason, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
