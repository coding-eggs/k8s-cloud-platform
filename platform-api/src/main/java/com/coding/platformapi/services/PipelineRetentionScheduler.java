package com.coding.platformapi.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** 调度流水线历史清理，在清理事务之外处理失败。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PipelineRetentionScheduler {

    private final PipelineRetentionService retention;

    /** 默认每天 03:17 错开整点执行，失败后等下次调度重试。 */
    @Scheduled(cron = "${platform.pipeline.log.retention-cron:0 17 3 * * *}")
    public void nightly() {
        try {
            // 通过独立服务的事务代理清理，删除运行记录失败时一并回滚日志删除。
            retention.purge(Instant.now());
        } catch (Exception failure) {
            // 数据库异常可能包含 SQL 和运行标识，只记录异常类型。
            log.warn("流水线运行保留清理失败，下次调度重试，异常类型 {}", failure.getClass().getSimpleName());
        }
    }
}
