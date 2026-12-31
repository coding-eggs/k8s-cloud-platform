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

    /**
     * 按集群和项目名串行执行同步操作，最多等待 30 秒获取锁。
     * 调用期间挂起外层事务，以便读取已提交的最新台账。回调中的数据库写入须在释放锁前提交。
     *
     * @param <T> 同步操作的返回类型
     * @param clusterId Harbor 所在集群的标识
     * @param project 集群内的 Harbor 项目名
     * @param action 取得项目锁后在当前线程执行的同步操作
     * @return 同步操作的返回值
     * @throws CloudPlatformException 等待锁超时、等待被中断或项目锁已失效
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public <T> T withLock(String clusterId, String project, Supplier<T> action) {
        try {
            // 集群和项目共同组成锁键，同一集群同名项目的变更串行执行。
            return locks.withLock(key(clusterId, project), WAIT_TIME, action);
        } catch (DistributedLockException e) {
            throw syncFailure(project, e);
        }
    }

    /**
     * 确认当前执行方仍持有项目锁。
     *
     * @param clusterId 目标集群标识
     * @param project 与集群标识共同确定锁范围的 Harbor 项目名
     */
    public void requireOwnership(String clusterId, String project) {
        try {
            // 用与加锁相同的集群和项目核验锁归属，避免失锁后继续写入。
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
