package com.coding.common.lock;

/** 获取分布式锁或校验持锁状态时的失败原因。 */
public final class DistributedLockException extends RuntimeException {
    /** 区分分布式锁操作的失败原因。 */
    public enum Reason { BUSY, INTERRUPTED, LOST }

    private final Reason reason;

    DistributedLockException(Reason reason, String key, Throwable cause) {
        super("Distributed lock " + key + ": " + reason, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
