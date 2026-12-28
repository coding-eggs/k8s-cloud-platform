package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 一次拓扑请求的并行查询共用截止时间。保留底层任务句柄，便于中断尚未完成的阻塞请求。 */
@Slf4j
final class TopologyQueryBatch implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final long deadline;
    private final List<Future<?>> workers = new ArrayList<>();
    private final CompletableFuture<Void> requiredFailure = new CompletableFuture<>();

    TopologyQueryBatch(ThreadPoolExecutor executor, Duration timeout) {
        this.executor = executor;
        this.deadline = System.nanoTime() + timeout.toNanos();
    }

    /** 必需查询失败时立即唤醒调用方，不能等较慢的其他结果。 */
    <T> CompletableFuture<List<T>> required(Supplier<List<T>> query) {
        return submit(query).whenComplete((rows, failure) -> {
            if (failure != null) {
                requiredFailure.completeExceptionally(failure);
            }
        });
    }

    /** 允许降级的查询独立处理超时、拒绝和上游错误。 */
    <T> CompletableFuture<List<T>> optional(String name, Supplier<List<T>> query) {
        return submit(query).exceptionally(failure -> {
            log.warn("拓扑 {} 查询未完成，已忽略该项，异常类型 {}", name, failure.getClass().getSimpleName());
            return List.of();
        });
    }

    private <T> CompletableFuture<List<T>> submit(Supplier<List<T>> query) {
        try {
            // 每次提交都捕获调用者身份，复用工作线程时由 Spring 在任务结束后还原。
            CompletableFuture<List<T>> result = CompletableFuture.supplyAsync(query, task ->
                    workers.add(executor.submit(new DelegatingSecurityContextRunnable(task))));
            return result.orTimeout(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException rejected) {
            return CompletableFuture.failedFuture(new CloudPlatformException(EnumResponseType.ERROR,
                    "网格拓扑查询繁忙，请稍后重试"));
        }
    }

    /** 正常返回时所有结果均已就绪，失败时保留必需查询抛出的原始原因。 */
    void await(CompletableFuture<?>... results) {
        try {
            CompletableFuture.anyOf(requiredFailure, CompletableFuture.allOf(results)).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CompletionException(interrupted);
        } catch (ExecutionException failed) {
            throw new CompletionException(failed.getCause());
        }
    }

    @Override
    public void close() {
        // CompletableFuture 自身取消不会中断实际 HTTP 调用，必须取消执行器返回的任务。
        boolean cancelled = false;
        for (Future<?> worker : workers) {
            cancelled |= worker.cancel(true);
        }
        if (cancelled) {
            executor.purge();
        }
    }
}
