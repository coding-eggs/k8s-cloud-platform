package com.coding.platformapi.services;

import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.models.PipelineSourceRefDTO;
import com.coding.platformapi.outbound.OutboundProxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 通过固定 SHA 跳过网络，在凭据检查和历史基线查询处观察生产代码的并发与取消。 */
@Timeout(15)
class SourcePreviewConcurrencyTest {
    private final CredentialService credentials = mock(CredentialService.class);
    private final PlatformPipelineRunMapper runs = mock(PlatformPipelineRunMapper.class);
    private final SourcePreviewService service = new SourcePreviewService(
            credentials, runs, OutboundProxy.disabled(), 30000, 200);

    @AfterEach
    void closePreview() {
        service.shutdown();
    }

    private static Map<String, String> pins(int count) {
        Map<String, String> pins = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            pins.put("git-" + i, "a".repeat(40));
        }
        return pins;
    }

    private static String canvas(Map<String, String> pins) {
        return pins.keySet().stream().map(id -> """
                {"id":"%s","type":"git","config":{"repo":"https://git.invalid/repo","connectionId":"%s"}}
                """.formatted(id, id)).collect(Collectors.joining(",", "{\"nodes\":[", "]}"));
    }

    private static PipelineConnectionRef authorized(String id) {
        return new PipelineConnectionRef(id, "https://git.invalid", null, null, null, true);
    }

    /** 同一请求限制 4 个节点，多个请求共同使用 16 个名额。排队不改变返回顺序。 */
    @ParameterizedTest
    @CsvSource({"1, 8, 4", "5, 5, 16"})
    void concurrentRequestsRespectBothLimits(int requests, int nodes, int bound) throws Exception {
        CountDownLatch full = new CountDownLatch(bound);
        CountDownLatch overflow = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        when(credentials.resolveForPipeline(anyString(), eq("GIT"), eq("t1"))).thenAnswer(call -> {
            if (active.incrementAndGet() > bound) {
                overflow.countDown();
            }
            full.countDown();
            try {
                assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
                return authorized(call.getArgument(0));
            } finally {
                active.decrementAndGet();
            }
        });
        Map<String, String> pins = pins(nodes);
        String json = canvas(pins);
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<PipelineSourceRefDTO>>> responses = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                responses.add(callers.submit(() -> service.resolve("p", json, "t1", pins, false)));
            }
            try {
                assertThat(full.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(overflow.await(250, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                release.countDown();
            }
            for (Future<List<PipelineSourceRefDTO>> response : responses) {
                List<PipelineSourceRefDTO> result = response.get(5, TimeUnit.SECONDS);
                assertThat(result).extracting(PipelineSourceRefDTO::nodeId).containsExactlyElementsOf(pins.keySet());
                assertThat(result).allMatch(row -> row.error() == null);
            }
        }
        assertThat(active).hasValue(0);
    }

    /** 一个请求只查一次近期运行。按节点匹配基线，不能把其他节点的提交挪过来。 */
    @Test
    void recentRunsAreLoadedOncePerRequestWithoutCrossingNodesOrRequests() {
        Map<String, String> pins = pins(5);
        String json = canvas(pins);
        String sha = "b".repeat(40);
        PlatformPipelineRun prior = new PlatformPipelineRun();
        prior.setRunName("prior");
        prior.setSourceJson("""
                [{"nodeId":"git-3","repo":"https://git.invalid/repo","revision":"","sha":"%s"}]
                """.formatted(sha));
        when(credentials.resolveForPipeline(anyString(), eq("GIT"), eq("t1")))
                .thenAnswer(call -> authorized(call.getArgument(0)));
        when(runs.listRecentSucceeded("p", 20)).thenReturn(List.of(prior));

        List<PipelineSourceRefDTO> first = service.resolve("p", json, "t1", pins, false);
        assertThat(first).filteredOn(row -> sha.equals(row.baseSha()))
                .extracting(PipelineSourceRefDTO::nodeId).containsExactly("git-3");
        verify(runs).listRecentSucceeded("p", 20);
        when(runs.listRecentSucceeded("p", 20)).thenThrow(new IllegalStateException("history unavailable"));
        List<PipelineSourceRefDTO> again = service.resolve("p", json, "t1", pins, false);
        assertThat(again).allMatch(row -> row.baseSha() == null && row.sha().equals("a".repeat(40)));
        verify(runs, times(2)).listRecentSucceeded("p", 20);
    }

    /** 超时或调用线程被中断时不等待忽略中断的外部调用，保留已完成的节点，阻止晚到的任务继续读库。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationDoesNotWaitForAnUncooperativeLookup(boolean cancelCaller) throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch fast = new CountDownLatch(1);
        when(credentials.resolveForPipeline("git-0", "GIT", "t1")).thenAnswer(call -> {
            blocked.countDown();
            try {
                resume.await(7, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // 模拟底层驱动收到取消后仍需等待清理，并且清除了中断标记。
                interrupted.countDown();
                resume.await(7, TimeUnit.SECONDS);
            } finally {
                finished.countDown();
            }
            return authorized("git-0");
        });
        when(credentials.resolveForPipeline("git-1", "GIT", "t1")).thenReturn(authorized("git-1"));
        when(runs.listRecentSucceeded("p", 20)).thenAnswer(call -> {
            fast.countDown();
            return List.of();
        });
        Map<String, String> pinned = pins(2);
        AtomicReference<Thread> caller = new AtomicReference<>();
        AtomicBoolean signal = new AtomicBoolean();
        try (AnnotationConfigApplicationContext context = previewContext(cancelCaller ? 5000 : 600);
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            SourcePreviewService preview = context.getBean(SourcePreviewService.class);
            Future<List<PipelineSourceRefDTO>> response = callers.submit(() -> {
                caller.set(Thread.currentThread());
                List<PipelineSourceRefDTO> out = preview.resolve("p", canvas(pinned), "t1", pinned, false);
                signal.set(Thread.currentThread().isInterrupted());
                return out;
            });
            try {
                assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(fast.await(2, TimeUnit.SECONDS)).isTrue();
                if (cancelCaller) {
                    caller.get().interrupt();
                }
                List<PipelineSourceRefDTO> result = response.get(2, TimeUnit.SECONDS);
                assertThat(result).extracting(PipelineSourceRefDTO::nodeId).containsExactly("git-0", "git-1");
                assertThat(result.getFirst().error()).contains(cancelCaller ? "中断" : "超时");
                assertThat(signal.get()).isEqualTo(cancelCaller);
                if (!cancelCaller) {
                    assertThat(result.getLast().sha()).isEqualTo(pinned.get("git-1"));
                }
                assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(finished.getCount()).isOne();
            } finally {
                resume.countDown();
                assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
            }
        }
        verify(runs).listRecentSucceeded("p", 20);
    }

    private AnnotationConfigApplicationContext previewContext(int deadlineMs) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("preview-test", Map.of(
                "platform.pipeline.preview.batch-timeout-ms", deadlineMs,
                "platform.pipeline.preview.max-concurrent", 2,
                "platform.pipeline.preview.max-per-request", 2)));
        context.registerBean(CredentialService.class, () -> credentials);
        context.registerBean(PlatformPipelineRunMapper.class, () -> runs);
        context.registerBean(OutboundProxy.class, OutboundProxy::disabled);
        context.register(SourcePreviewService.class);
        context.refresh();
        return context;
    }

    /** 历史表查询超时只影响基线。已经校验过连接的固定 SHA 仍要随本次运行保存。 */
    @Test
    void slowHistoryCannotDiscardAnAlreadyVerifiedCommit() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        when(credentials.resolveForPipeline("git-0", "GIT", "t1")).thenReturn(authorized("git-0"));
        when(runs.listRecentSucceeded("p", 20)).thenAnswer(call -> {
            try {
                resume.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                stopped.countDown();
                resume.await(5, TimeUnit.SECONDS);
            }
            return List.of();
        }).thenReturn(List.of());
        Map<String, String> pinned = pins(1);
        try (AnnotationConfigApplicationContext context = previewContext(500)) {
            SourcePreviewService preview = context.getBean(SourcePreviewService.class);
            try {
                PipelineSourceRefDTO row = preview.resolve("p", canvas(pinned), "t1", pinned, false).getFirst();
                assertThat(stopped.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(row.sha()).isEqualTo(pinned.get("git-0"));
                assertThat(row.error()).isNull();
                assertThat(row.warning()).contains("超时");
                assertThat(row.baseKind()).isEqualTo("none");
            } finally {
                resume.countDown();
            }
            PipelineSourceRefDTO retry = preview.resolve("p", canvas(pinned), "t1", pinned, false).getFirst();
            assertThat(retry.sha()).isEqualTo(pinned.get("git-0"));
            assertThat(retry.warning()).isNull();
        }
        verify(runs, times(2)).listRecentSucceeded("p", 20);
    }
}
