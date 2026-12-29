package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import com.coding.platformapi.registry.RegistrySuggestExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 概览每几秒轮询一次：新版本查询必须有界 —— 同一 (租户, 仓库, 线上 tag) 在 TTL 内最多问一次 Harbor，
 * 失败也记（负缓存），冷启动一次最多等执行器的总预算。
 */
class AppImageUpdatesTest {

    /** 内存版缓存：getMany / setMany 真的存取 */
    static class MemCache extends RedisJsonCache {
        final Map<String, Object> store = new ConcurrentHashMap<>();

        MemCache() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Map<String, T> getMany(Collection<String> keys, TypeReference<T> type) {
            Map<String, T> out = new LinkedHashMap<>();
            for (String k : keys) {
                if (store.containsKey(k)) {
                    out.put(k, (T) store.get(k));
                }
            }
            return out;
        }

        @Override
        public <T> void setMany(Map<String, T> values, Duration ttl) {
            store.putAll(values);
        }
    }

    private final RegistryService registry = mock(RegistryService.class);
    private final MemCache cache = new MemCache();
    private final AppImageUpdates updates = new AppImageUpdates(registry, cache, new RegistrySuggestExecutor());

    private static AppImageUpdates.Probe probe(String repo, String tag) {
        return new AppImageUpdates.Probe(repo, tag);
    }

    @Test
    void returnsNewTagPerServiceKey() {
        when(registry.newerTag(eq("harbor.x/p/api"), eq("1.0"), eq("t1"), any(Deadline.class))).thenReturn("1.1");
        when(registry.newerTag(eq("harbor.x/p/job"), eq("2.0"), eq("t1"), any(Deadline.class))).thenReturn(null);

        Map<String, String> out = updates.newTags(Map.of(
                "api", probe("harbor.x/p/api", "1.0"), "job", probe("harbor.x/p/job", "2.0")), "t1");

        assertThat(out).containsEntry("api", "1.1").doesNotContainKey("job");
    }

    @Test
    void secondPollIsServedFromCacheWithoutTouchingHarbor() {
        when(registry.newerTag(eq("harbor.x/p/api"), eq("1.0"), eq("t1"), any(Deadline.class))).thenReturn("1.1");
        Map<String, AppImageUpdates.Probe> in = Map.of("api", probe("harbor.x/p/api", "1.0"));

        updates.newTags(in, "t1");
        Map<String, String> again = updates.newTags(in, "t1");

        assertThat(again).containsEntry("api", "1.1");
        verify(registry, times(1)).newerTag(anyString(), anyString(), any(), any(Deadline.class));
    }

    @Test
    void failuresAreCachedTooSoADownHarborIsNotHammeredEveryPoll() {
        when(registry.newerTag(anyString(), anyString(), any(), any(Deadline.class)))
                .thenThrow(new IllegalStateException("down"));
        Map<String, AppImageUpdates.Probe> in = Map.of("api", probe("harbor.x/p/api", "1.0"));

        assertThat(updates.newTags(in, "t1")).isEmpty();
        assertThat(updates.newTags(in, "t1")).isEmpty();
        assertThat(updates.newTags(in, "t1")).isEmpty();

        verify(registry, times(1)).newerTag(anyString(), anyString(), any(), any(Deadline.class));
    }

    @Test
    void servicesSharingTheSameImageShareOneLookup() {
        when(registry.newerTag(eq("harbor.x/p/api"), eq("1.0"), eq("t1"), any(Deadline.class))).thenReturn("1.1");

        Map<String, String> out = updates.newTags(Map.of(
                "a", probe("harbor.x/p/api", "1.0"), "b", probe("harbor.x/p/api", "1.0")), "t1");

        assertThat(out).containsEntry("a", "1.1").containsEntry("b", "1.1");
        verify(registry, times(1)).newerTag(anyString(), anyString(), any(), any(Deadline.class));
    }

    @Test
    void cacheIsPerTenant() {
        when(registry.newerTag(eq("harbor.x/p/api"), eq("1.0"), eq("t1"), any(Deadline.class))).thenReturn("1.1");
        when(registry.newerTag(eq("harbor.x/p/api"), eq("1.0"), eq("t2"), any(Deadline.class))).thenReturn(null);
        Map<String, AppImageUpdates.Probe> in = Map.of("api", probe("harbor.x/p/api", "1.0"));

        assertThat(updates.newTags(in, "t1")).containsEntry("api", "1.1");
        assertThat(updates.newTags(in, "t2")).isEmpty();
    }

    /** 同一租户、仓库和版本的冷缓存查询可以合并。不同的授权或租户不共享在途结果。 */
    @ParameterizedTest
    @CsvSource({"t1,first,true", "t1,second,false", "t2,first,false"})
    void concurrentPollsShareOnlyTheSameIdentity(String tenant, String identity, boolean shared) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch duplicate = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(registry.newerTag(anyString(), anyString(), any(), any(Deadline.class))).thenAnswer(call -> {
            if (calls.incrementAndGet() > 1) {
                duplicate.countDown();
            }
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return call.getArgument(2, String.class) + "-" + K8sServerGateway.delegatedAuthorization();
        });
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> first = callers.submit(() -> hintAs("t1", "first"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            Future<String> second = callers.submit(() -> hintAs(tenant, identity));
            try {
                assertThat(duplicate.await(shared ? 250 : 1500, TimeUnit.MILLISECONDS)).isEqualTo(!shared);
            } finally {
                release.countDown();
            }
            assertThat(first.get(4, TimeUnit.SECONDS)).isEqualTo("t1-first");
            assertThat(second.get(4, TimeUnit.SECONDS)).isEqualTo(tenant + "-" + identity);
        }
        assertThat(calls).hasValue(shared ? 1 : 2);
    }

    private String hintAs(String tenant, String identity) {
        AtomicReference<String> tag = new AtomicReference<>();
        K8sServerGateway.runAs(identity, () ->
                tag.set(updates.newTags(Map.of("app", probe("harbor.x/p/app", "v1")), tenant).get("app")));
        return tag.get();
    }

    /** 执行器取消的请求没有查询结论，后续轮询能立即重新查。其他仓库的成功结果仍能命中缓存。 */
    @Test
    void timeoutDoesNotHideUpdatesForTheNextTwoMinutes() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        when(registry.newerTag(eq("harbor.x/p/slow"), eq("1"), eq("t"), any(Deadline.class))).thenAnswer(call -> {
            try {
                new CountDownLatch(1).await(8, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                interrupted.countDown();
            }
            return null;
        }).thenReturn("2");
        when(registry.newerTag(eq("harbor.x/p/fast"), eq("1"), eq("t"), any(Deadline.class))).thenReturn("3");
        Map<String, AppImageUpdates.Probe> probes = Map.of("slow", probe("harbor.x/p/slow", "1"),
                "fast", probe("harbor.x/p/fast", "1"));

        assertThat(updates.newTags(probes, "t")).containsOnlyKeys("fast").containsEntry("fast", "3");
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(updates.newTags(probes, "t")).containsEntry("slow", "2").containsEntry("fast", "3");
        verify(registry, times(1)).newerTag(eq("harbor.x/p/fast"), eq("1"), eq("t"), any(Deadline.class));
    }

    /** 仓库主动取消时没有查询结论，下一次轮询应立即重试。 */
    @Test
    void explicitCancellationDoesNotPopulateNegativeCache() {
        when(registry.newerTag(eq("harbor.x/p/job"), eq("1"), eq("t"), any(Deadline.class)))
                .thenThrow(new CancellationException("r15-private-cancel")).thenReturn("2");
        Map<String, AppImageUpdates.Probe> pending = Map.of("job", probe("harbor.x/p/job", "1"));
        assertThat(updates.newTags(pending, "t")).isEmpty();
        assertThat(updates.newTags(pending, "t")).containsEntry("job", "2");
    }
}
