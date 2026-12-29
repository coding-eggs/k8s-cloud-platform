package com.coding.platformapi.registry;

import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.outbound.BoundedQueryExecutor;
import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** 镜像补全和新版本提示共用并发名额。只合并租户、委托身份和查询内容均相同的在途请求。 */
@Slf4j
@Component
public class RegistrySuggestExecutor {

    private final BoundedQueryExecutor queries;
    private final long timeoutMs;
    private final ConcurrentMap<QueryKey, FutureTask<List<String>>> inFlight = new ConcurrentHashMap<>();

    /** 使用默认的并发上限和三秒整批预算。 */
    public RegistrySuggestExecutor() {
        this(16, 3000);
    }

    /**
     * @param concurrency 本实例同时执行的镜像查询上限
     * @param timeoutMs 单批等待时间，包含预检和排队，单位毫秒
     */
    @Autowired
    public RegistrySuggestExecutor(@Value("${platform.registry.suggest.max-concurrent:16}") int concurrency,
                                   @Value("${platform.registry.suggest.timeout-ms:3000}") long timeoutMs) {
        if (timeoutMs < 1) {
            throw new IllegalArgumentException("镜像查询超时必须为正数");
        }
        this.timeoutMs = timeoutMs;
        ThreadFactory threads = Thread.ofVirtual().name("registry-query-", 0)
                .inheritInheritableThreadLocals(false).factory();
        this.queries = new BoundedQueryExecutor(concurrency, concurrency, task -> {
            // 只复制本次调用的有效委托凭据，不传递 Servlet 请求对象。
            String authorization = K8sServerGateway.effectiveAuthorization();
            return threads.newThread(() -> K8sServerGateway.runAs(authorization, task));
        });
    }

    /** 在读取来源前开始计时，后续查询只使用剩余预算。 */
    public Deadline deadline() {
        return queries.deadline(timeoutMs);
    }

    /** 受限地读取补全来源。保留原有业务异常，只有超时、中断和停机才使用指定的降级值。 */
    public <T> T prepare(Deadline deadline, Supplier<T> loader, T fallback) {
        FutureTask<T> load = new FutureTask<>(loader::get);
        queries.execute(List.of(load), deadline);
        if (load.state() == Future.State.FAILED && deadline.active()) {
            Throwable cause = load.exceptionNow();
            if (cause instanceof CancellationException) {
                return fallback;
            }
            if (cause instanceof RuntimeException failure) {
                throw failure;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("读取镜像查询来源失败", cause);
        }
        return load.state() == Future.State.SUCCESS ? load.resultNow() : fallback;
    }

    /** 普通查询保持输入顺序。连接失败、取消或超时只让对应位置为空。 */
    public List<List<String>> allOf(List<Callable<List<String>>> tasks) {
        if (tasks == null || tasks.isEmpty()) {
            return List.of();
        }
        Deadline deadline = deadline();
        List<FutureTask<List<String>>> work = tasks.stream().map(FutureTask::new).toList();
        queries.execute(work, deadline);
        return work.stream().map(task -> {
            List<String> values = result(task, deadline);
            return values == null ? List.<String>of() : values;
        }).toList();
    }

    /**
     * 按业务键合并相同查询。只有首次提交者占用执行名额，等待方超时不取消其他请求的任务。
     *
     * @param tenantId 当前租户，平台身份可为空
     * @param tasks 按查询内容区分的任务，键不含调用者凭据
     * @param deadline 本次请求的截止时间
     * @return 已完成的查询结果。正常空结果保留键，未完成的键不参与缓存写入
     */
    public Map<String, List<String>> query(String tenantId, Map<String, Callable<List<String>>> tasks,
                                            Deadline deadline) {
        if (tasks.isEmpty() || !deadline.active()) {
            return Map.of();
        }
        String authorization = K8sServerGateway.effectiveAuthorization();
        Map<QueryKey, FutureTask<List<String>>> owned = new LinkedHashMap<>();
        Map<String, FutureTask<List<String>>> requested = new LinkedHashMap<>();
        try {
            // 仅新登记的任务由本次请求调度。其他请求直接等待先到者的结果，不占用查询名额。
            tasks.forEach((key, loader) -> {
                QueryKey queryKey = new QueryKey(tenantId, authorization, key);
                FutureTask<List<String>> task = new FutureTask<>(loader);
                FutureTask<List<String>> existing = inFlight.putIfAbsent(queryKey, task);
                if (existing == null) {
                    owned.put(queryKey, task);
                }
                requested.put(key, existing == null ? task : existing);
            });
            // 先启动本次负责的查询，再等待其他批次的结果，避免以持有名额的方式相互等待。
            queries.execute(owned.values(), deadline);
            Map<String, List<String>> completed = new LinkedHashMap<>();
            requested.forEach((key, task) -> {
                List<String> values = result(task, deadline);
                if (values != null) {
                    completed.put(key, values);
                }
            });
            return completed;
        } finally {
            // 只移除本次登记的任务，失败和取消也允许下一次请求重新查询。
            owned.forEach(inFlight::remove);
        }
    }

    /** 已完成的来源即使排在慢来源之后也可以读取，不再为下一条重置等待时间。 */
    private static List<String> result(FutureTask<List<String>> task, Deadline deadline) {
        try {
            return task.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failed) {
            log.warn("镜像候选查询失败，忽略该来源，异常类型={}", failed.getCause().getClass().getSimpleName());
        } catch (CancellationException | TimeoutException stopped) {
            log.debug("镜像候选查询已取消或超时，异常类型={}", stopped.getClass().getSimpleName());
        }
        return null;
    }

    /** 停机时取消只读请求，不影响其他业务的执行器。 */
    @PreDestroy
    void shutdown() {
        queries.close();
    }

    /**
     * 仅用于进程内的在途匹配，不写日志或缓存。
     *
     * @param tenantId 当前租户范围
     * @param authorization 发起人当前生效的委托身份
     * @param key 镜像查询业务键
     */
    private record QueryKey(String tenantId, String authorization, String key) {
        @Override
        public String toString() {
            return "QueryKey[redacted]";
        }
    }
}
