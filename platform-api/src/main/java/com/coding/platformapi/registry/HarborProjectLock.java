package com.coding.platformapi.registry;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.lock.DistributedLockException;
import com.coding.common.lock.DistributedLockExecutor;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.function.Supplier;

/** Harbor 的项目键、等待时间与同步事务边界。 */
@Component
@RequiredArgsConstructor
public class HarborProjectLock {
    private static final Duration WAIT_TIME = Duration.ofSeconds(30);
    private final DistributedLockExecutor locks;

    // 锁内读取已提交的最新台账，MyBatis 写入须在释放锁前提交。
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public <T> T withLock(String clusterId, String project, Supplier<T> action) {
        try {
            return locks.withLock(key(clusterId, project), WAIT_TIME, action);
        } catch (DistributedLockException e) {
            throw syncFailure(project, e);
        }
    }

    /**
     * 确认当前执行方仍持有项目锁。
     *
     * @param clusterId 目标集群标识
     */
    public void requireOwnership(String clusterId, String project) {
        try {
            locks.requireOwnership(key(clusterId, project));
        } catch (DistributedLockException e) {
            throw syncFailure(project, e);
        }
    }

    private static String key(String clusterId, String project) {
        // 加锁和校验持有权共用集群与项目组成的键，不同集群的同名项目使用不同的锁。
        return "harbor-project:" + clusterId + ":" + project;
    }

    private static CloudPlatformException syncFailure(String project, DistributedLockException e) {
        String message = switch (e.reason()) {
            case BUSY -> "Harbor 项目 " + project + " 正在同步，请稍后重试";
            case INTERRUPTED -> "等待 Harbor 项目同步被中断";
            case LOST -> "Harbor 项目 " + project + " 的同步锁已失效";
        };
        return new CloudPlatformException(EnumResponseType.ERROR.getCode(), message, e);
    }
}
