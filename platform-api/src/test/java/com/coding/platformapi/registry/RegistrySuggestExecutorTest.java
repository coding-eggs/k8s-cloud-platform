package com.coding.platformapi.registry;

import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 补全的**并发出口**。一次输入可能要让 N 条连接各自查一次 ——
 * 串行会把整条时间线拖到「最慢那条 × N」，而补全是每按键一次的高频动作。
 *
 * <p>它守的不变量有两条，且都是**逐连接**的（spec §2.5）：
 * 一条超时/抛异常只影响它自己；任一情况都**不把异常抛给调用方**。
 */
class RegistrySuggestExecutorTest {

    @Test
    void registryWorkersForwardOnlyTheActiveCredentialAndDoNotLeakItToTheNextCall() {
        RegistrySuggestExecutor ex = new RegistrySuggestExecutor();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer request");
        Callable<List<String>> probe = () -> List.of(
                String.valueOf(K8sServerGateway.delegatedAuthorization()),
                String.valueOf(RequestContextHolder.getRequestAttributes()));
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            assertThat(ex.allOf(List.of(probe, probe))).containsExactly(
                    List.of("Bearer request", "null"), List.of("Bearer request", "null"));
            K8sServerGateway.runAs("Bearer delegated", () ->
                    assertThat(ex.allOf(List.of(probe))).containsExactly(List.of("Bearer delegated", "null")));
            RequestContextHolder.resetRequestAttributes();
            assertThat(ex.allOf(List.of(probe))).containsExactly(List.of("null", "null"));
        } finally {
            RequestContextHolder.resetRequestAttributes();
            ex.shutdown();
        }
    }

    /** 人为阻塞一个候选查询，检查其他查询是否仍能返回。 */
    @Test
    void aHungTaskDoesNotDelayTheOthers() {
        // 串行的话一条黑洞连接会把整条时间线拖到「最慢 × N」——
        // RegistryHttpClient 单条最坏是连接 5s + 读 10s = 15s
        RegistrySuggestExecutor ex = new RegistrySuggestExecutor();
        long start = System.currentTimeMillis();

        List<List<String>> out = ex.allOf(List.of(
                () -> List.of("fast"),
                () -> {
                    Thread.sleep(30_000);
                    return List.of("never");
                }));

        assertThat(out.get(0)).containsExactly("fast");
        assertThat(out.get(1)).as("被取消 → 按空算").isEmpty();
        assertThat(System.currentTimeMillis() - start).isLessThan(10_000);
        ex.shutdown();
    }

    @Test
    void aThrowingTaskBecomesAnEmptyResultNotAPropagatedException() {
        RegistrySuggestExecutor ex = new RegistrySuggestExecutor();

        List<List<String>> out = ex.allOf(List.of(
                () -> {
                    throw new IllegalStateException("boom");
                },
                () -> List.of("ok")));

        assertThat(out.get(0)).isEmpty();
        assertThat(out.get(1)).containsExactly("ok");
        ex.shutdown();
    }

    @Test
    void resultsKeepTheSameOrderAsTheTasks() {
        // 保留按任务顺序返回的约定，某个任务失败也不改变其他任务的位置。
        RegistrySuggestExecutor ex = new RegistrySuggestExecutor();

        List<List<String>> out = ex.allOf(List.of(
                () -> List.of("a"),
                () -> List.of("b"),
                () -> List.of("c")));

        assertThat(out).containsExactly(List.of("a"), List.of("b"), List.of("c"));
        ex.shutdown();
    }

    @Test
    void noTasksYieldsNoResults() {
        RegistrySuggestExecutor ex = new RegistrySuggestExecutor();
        assertThat(ex.allOf(List.of())).isEmpty();
        assertThat(ex.allOf(null)).isEmpty();
        ex.shutdown();
    }

    /** 补全和版本提示共用并发上限，等到容量释放后保留每个任务的原位置。 */
    @Test
    void batchesShareCapacityWithoutDroppingQueuedWork() throws Exception {
        RegistrySuggestExecutor queries = new RegistrySuggestExecutor();
        AtomicInteger active = new AtomicInteger();
        CountDownLatch full = new CountDownLatch(16);
        CountDownLatch overflow = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Callable<List<String>> task = () -> {
            if (active.incrementAndGet() > 16) {
                overflow.countDown();
            }
            full.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
                return List.of("ok");
            } finally {
                active.decrementAndGet();
            }
        };
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<List<String>>> first = callers.submit(() -> queries.allOf(Collections.nCopies(12, task)));
            Future<List<List<String>>> second = callers.submit(() -> queries.allOf(Collections.nCopies(12, task)));
            try {
                assertThat(full.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(overflow.await(250, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(first.get(4, TimeUnit.SECONDS)).hasSize(12).containsOnly(List.of("ok"));
            assertThat(second.get(4, TimeUnit.SECONDS)).hasSize(12).containsOnly(List.of("ok"));
        } finally {
            queries.shutdown();
        }
    }

    /** 停机期间拒绝新查询也要按原来每个来源一个空结果的约定降级。 */
    @Test
    void shutdownRejectsWithoutCallingSources() {
        RegistrySuggestExecutor queries = new RegistrySuggestExecutor();
        queries.shutdown();
        AtomicInteger entered = new AtomicInteger();
        Callable<List<String>> task = () -> List.of(String.valueOf(entered.incrementAndGet()));
        assertThat(queries.allOf(List.of(task, task))).containsExactly(List.of(), List.of());
        assertThat(entered).hasValue(0);
    }

    /** 同一镜像的等待方先超时。原发起方仍能收到结果，完成后新的查询可重新执行。 */
    @Test
    void joiningCallerCannotCancelTheOwnerOrLeaveStaleResults() throws Exception {
        RegistrySuggestExecutor executor = new RegistrySuggestExecutor(2, 5000);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        Map<String, Callable<List<String>>> tasks = Map.of("image", () -> {
            int call = calls.incrementAndGet();
            started.countDown();
            release.await(4, TimeUnit.SECONDS);
            return List.of("v" + call);
        });
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Map<String, List<String>>> owner =
                    callers.submit(() -> executor.query("tenant", tasks, executor.deadline()));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(executor.query("tenant", tasks, new Deadline(150))).isEmpty();
                assertThat(calls).hasValue(1);
                assertThat(owner.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(owner.get(2, TimeUnit.SECONDS)).containsEntry("image", List.of("v1"));
            assertThat(executor.query("tenant", tasks, executor.deadline())).containsEntry("image", List.of("v2"));
        } finally {
            executor.shutdown();
        }
    }

    /** 停机中断被客户端消耗后，剩余逻辑仍能看到整批取消，不能发起下一次请求或写入空结果。 */
    @Test
    void shutdownIsVisibleToAnActiveQueryEvenWhenItsClientClearsTheInterrupt() throws Exception {
        RegistrySuggestExecutor executor = new RegistrySuggestExecutor(1, 5000);
        Deadline deadline = executor.deadline();
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean continued = new AtomicBoolean();
        Map<String, Callable<List<String>>> tasks = Map.of("image", () -> {
            started.countDown();
            try {
                new CountDownLatch(1).await(4, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                continued.set(deadline.active());
            }
            deadline.check();
            return List.of();
        });
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Map<String, List<String>>> response = callers.submit(() -> executor.query("tenant", tasks, deadline));
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            executor.shutdown();
            assertThat(response.get(2, TimeUnit.SECONDS)).isEmpty();
            assertThat(continued).isFalse();
        } finally {
            executor.shutdown();
        }
    }

    /** 读取可见来源时发生的业务异常继续抛给调用方，不能与真正的空来源混淆。 */
    @Test
    void sourceDiscoveryPreservesTheOriginalBusinessFailure() {
        RegistrySuggestExecutor executor = new RegistrySuggestExecutor();
        IllegalStateException rejected = new IllegalStateException("r15-private-source");
        try {
            assertThatThrownBy(() -> executor.prepare(executor.deadline(), () -> {
                throw rejected;
            }, null)).isSameAs(rejected);
        } finally {
            executor.shutdown();
        }
    }
}
