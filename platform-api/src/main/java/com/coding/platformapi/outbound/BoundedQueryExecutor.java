package com.coding.platformapi.outbound;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** 按业务独立限制虚拟线程查询。每批只启动指定数量的工作线程，各批共享本实例的外部访问名额。 */
@Slf4j
public final class BoundedQueryExecutor implements AutoCloseable {
    private final Semaphore permits;
    private final int perBatch;
    private final ExecutorService workers;

    /**
     * @param concurrency 本业务在当前实例允许同时执行的查询数
     * @param perBatch 单次请求最多使用的工作线程数
     * @param factory 由业务侧指定线程名称和需要传递的上下文
     */
    public BoundedQueryExecutor(int concurrency, int perBatch, ThreadFactory factory) {
        if (concurrency < 1 || perBatch < 1) {
            throw new IllegalArgumentException("查询并发上限必须为正数");
        }
        this.permits = new Semaphore(concurrency, true);
        this.perBatch = Math.min(concurrency, perBatch);
        this.workers = Executors.newThreadPerTaskExecutor(factory);
    }

    /** 从本次调用开始计时。停机时，即使外部客户端清除了中断标志，也不再继续后续步骤。 */
    public Deadline deadline(long timeoutMs) {
        return new Deadline(timeoutMs, workers::isShutdown);
    }

    /**
     * 在同一截止时间内执行本批任务。已完成的结果留在原任务中，超时、中断和停机时取消剩余任务。
     * 调用方只等本批预算，忽略中断的底层调用仍占用名额，直到实际退出。
     */
    public void execute(Collection<? extends FutureTask<?>> tasks, Deadline deadline) {
        if (tasks.isEmpty()) {
            return;
        }
        Queue<FutureTask<?>> pending = new ConcurrentLinkedQueue<>(tasks);
        Callable<Void> worker = () -> {
            drain(pending, deadline);
            return null;
        };
        // 工作线程逐个领取任务，不为排队的每个节点或仓库额外创建线程。
        int count = Math.min(perBatch, tasks.size());
        List<Future<Void>> running = new ArrayList<>(count);
        try {
            for (int i = 0; i < count && deadline.active(); i++) {
                running.add(workers.submit(worker));
            }
            for (Future<Void> work : running) {
                work.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException interrupted) {
            deadline.cancelled = true;
            Thread.currentThread().interrupt();
        } catch (TimeoutException expired) {
            deadline.cancelled = true;
        } catch (ExecutionException | RejectedExecutionException | CancellationException stopped) {
            deadline.cancelled = true;
            log.warn("查询执行器停止工作，取消未完成的查询，异常类型={}", stopped.getClass().getSimpleName());
        } finally {
            pending.clear();
            // 先封住未完成的结果，再中断工作线程。即使客户端清除了中断标志，也能看到取消状态。
            for (FutureTask<?> task : tasks) {
                task.cancel(false);
            }
            for (Future<Void> work : running) {
                work.cancel(true);
            }
        }
    }

    /** 每次只持有一个名额，任务真正返回后再交给下一位等待者。 */
    private void drain(Queue<FutureTask<?>> pending, Deadline deadline) throws InterruptedException {
        while (deadline.active() && !workers.isShutdown()) {
            FutureTask<?> task = pending.poll();
            if (task == null || !permits.tryAcquire(deadline.remainingNanos(), TimeUnit.NANOSECONDS)) {
                return;
            }
            try {
                deadline.check();
                task.run();
            } finally {
                permits.release();
            }
        }
    }

    /** 停机时中断只读查询和等待名额的工作线程。 */
    @Override
    public void close() {
        workers.shutdownNow();
    }

    /** 单次请求的预检、排队、查询和等待共用单调时钟，取消状态在工作线程之间可见。 */
    public static final class Deadline {
        private final long end;
        private final BooleanSupplier stopped;
        private volatile boolean cancelled;

        /** 只限制本次等待时间，不影响其他请求正在执行的任务。 */
        public Deadline(long timeoutMs) {
            this(timeoutMs, () -> false);
        }

        private Deadline(long timeoutMs, BooleanSupplier stopped) {
            this.stopped = stopped;
            if (timeoutMs < 1) {
                throw new IllegalArgumentException("查询超时必须为正数");
            }
            end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        }

        /** 已取消或时间耗尽时不再等待。 */
        public long remainingNanos() {
            return cancelled || stopped.getAsBoolean() ? 0 : Math.max(0, end - System.nanoTime());
        }

        /** 已超时或调用线程被中断时，不再发起后续远程调用。 */
        public boolean active() {
            return !Thread.currentThread().isInterrupted() && remainingNanos() > 0;
        }

        /** @throws CancellationException 本批超时、取消或当前线程已中断 */
        public void check() {
            if (!active()) {
                throw new CancellationException("查询已取消或超时");
            }
        }
    }
}
