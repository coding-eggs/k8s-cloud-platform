package com.coding.platformapi.outbound;

import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证等待、取消和真实资源释放各自的时机，不连接外部服务器。 */
@Timeout(12)
class BoundedQueryExecutorTest {
    private static final ThreadFactory THREADS = Thread.ofVirtual().factory();

    /** 名额由实际工作线程归还，提前返回的请求不能让下一个批次越过限制。 */
    @Test
    void timedOutWorkerRetainsItsPermitUntilTheUnderlyingCallExits() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        FutureTask<String> slow = new FutureTask<>(() -> {
            try {
                resume.await(6, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // 模拟清除中断标志后还要继续占用连接的客户端。
                interrupted.countDown();
                resume.await(6, TimeUnit.SECONDS);
            }
            return "late";
        });
        FutureTask<Integer> queued = new FutureTask<>(started::incrementAndGet);
        FutureTask<Integer> nextBatch = new FutureTask<>(started::incrementAndGet);
        try (BoundedQueryExecutor executor = new BoundedQueryExecutor(1, 2, THREADS)) {
            try {
                executor.execute(List.of(slow, queued), new Deadline(500));
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(slow.isCancelled()).isTrue();
                assertThat(queued.isCancelled()).isTrue();
                executor.execute(List.of(nextBatch), new Deadline(200));
                assertThat(nextBatch.isCancelled()).isTrue();
                assertThat(started).hasValue(0);
            } finally {
                resume.countDown();
            }
            FutureTask<Integer> retry = new FutureTask<>(started::incrementAndGet);
            executor.execute(List.of(retry), new Deadline(2000));
            assertThat(retry.resultNow()).isOne();
            assertThat(slow.state()).isEqualTo(Future.State.CANCELLED);
        }
    }

    /** 取消状态要早于客户端收到中断，否则清掉中断标志的客户端可能继续发起远程请求。 */
    @Test
    void interruptedCallerStopsFollowUpWorkBeforeSignallingWorkers() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        AtomicBoolean continued = new AtomicBoolean();
        AtomicBoolean interrupted = new AtomicBoolean();
        Deadline deadline = new Deadline(5000);
        FutureTask<String> slow = new FutureTask<>(() -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                continued.set(deadline.active());
                stopped.countDown();
            }
            return "discard";
        });
        try (BoundedQueryExecutor executor = new BoundedQueryExecutor(1, 1, THREADS)) {
            Thread caller = Thread.startVirtualThread(() -> {
                executor.execute(List.of(slow), deadline);
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue();
            caller.join(2000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(interrupted).isTrue();
            assertThat(continued).isFalse();
            assertThat(slow.isCancelled()).isTrue();
        }
    }

    /** 错误的配置直接拒绝，避免零容量导致所有请求都在等待。 */
    @Test
    void capacityAndTimeoutMustBePositive() {
        assertThatThrownBy(() -> new BoundedQueryExecutor(0, 1, THREADS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BoundedQueryExecutor(1, -1, THREADS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Deadline(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
