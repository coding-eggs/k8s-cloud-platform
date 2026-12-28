package com.coding.platformapi.metrics;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.metrics.dto.MeshTopologyResponse;
import com.coding.platformapi.metrics.labels.MeshErrorLabels;
import com.coding.platformapi.metrics.labels.WaypointPodLabels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证网格拓扑的并发、失败传播、超时和独立执行资源。 */
class MeshTopologyConcurrencyTest {

    /** 慢速可选查询超时只丢弃对应样本，必需查询超时必须失败。两者均要取消工作线程。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sharedDeadlineCancelsSlowQueries(boolean required) throws InterruptedException {
        K8sClusterMapper clusters = mock();
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterName("prod");
        when(clusters.selectByPrimaryKey("c1")).thenReturn(cluster);
        ThanosQueryClient client = mock();
        CountDownLatch interrupted = new CountDownLatch(1);
        Class<?> slow = required ? MeshErrorLabels.class : WaypointPodLabels.class;
        when(client.topology(anyString(), any())).thenAnswer(call -> {
            if (slow.equals(call.getArgument(1))) {
                try {
                    new CountDownLatch(1).await(6, TimeUnit.SECONDS);
                } catch (InterruptedException cancelled) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
            return List.of();
        });
        try (MetricsService service = new MetricsService(clusters, client, mock(), 6, Duration.ofMillis(500))) {
            if (required) {
                assertThatThrownBy(() -> service.meshTopology("c1", null, 300))
                        .isInstanceOf(CompletionException.class).hasRootCauseInstanceOf(TimeoutException.class);
            } else {
                assertThat(service.meshTopology("c1", null, 300).getEdges()).isEmpty();
            }
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    /** 队列饱和时不得在请求线程执行阻塞查询，也不能把必需查询的拒绝当作零流量。 */
    @Test
    void saturatedExecutorFailsFastAndReleasesCapacity() throws Exception {
        K8sClusterMapper clusters = mock();
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterName("prod");
        when(clusters.selectByPrimaryKey("c1")).thenReturn(cluster);
        ThanosQueryClient client = mock();
        CountDownLatch started = new CountDownLatch(6);
        CountDownLatch release = new CountDownLatch(1);
        when(client.topology(anyString(), any())).thenAnswer(call -> {
            started.countDown();
            release.await(10, TimeUnit.SECONDS);
            return List.of();
        });
        try (MetricsService service = new MetricsService(clusters, client, mock(), 6, Duration.ofSeconds(8));
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MeshTopologyResponse> busy = callers.submit(() -> service.meshTopology("c1", null, 300));
            List<CompletableFuture<MeshTopologyResponse>> queued;
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                // 三组请求共有九个必需查询，超过六个排队名额，交错提交也至少有一个必需查询被拒绝。
                queued = IntStream.range(0, 3).mapToObj(i ->
                        CompletableFuture.supplyAsync(() -> service.meshTopology("c1", null, 300), callers)).toList();
                assertThatThrownBy(() -> CompletableFuture.anyOf(queued.toArray(CompletableFuture<?>[]::new))
                        .get(2, TimeUnit.SECONDS)).hasRootCauseMessage("网格拓扑查询繁忙，请稍后重试");
            } finally {
                release.countDown();
            }
            assertThat(busy.get(3, TimeUnit.SECONDS).getEdges()).isEmpty();
            // 等所有调用方退出，后续请求不与上一批释放队列的过程竞争。
            for (CompletableFuture<MeshTopologyResponse> call : queued) {
                call.handle((result, error) -> null).get(3, TimeUnit.SECONDS);
            }
            assertThat(service.meshTopology("c1", null, 300).getEdges()).isEmpty();
        }
    }

    /** 正常查询保留完整结果，必需项失败时不再等慢速的 waypoint。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void parallelQueriesFailFastOnlyWhenARequiredQueryFails(boolean failErrors) throws Exception {
        K8sClusterMapper clusters = mock();
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterName("prod");
        when(clusters.selectByPrimaryKey("c1")).thenReturn(cluster);
        ThanosQueryClient client = mock();
        MetricsService service = new MetricsService(clusters, client, mock(K8sClient.class));

        ConcurrentLinkedQueue<String> names = new ConcurrentLinkedQueue<>();
        CountDownLatch started = new CountDownLatch(6);
        CountDownLatch othersReady = new CountDownLatch(5);
        CompletableFuture<Void> releaseOthers = new CompletableFuture<>();
        CompletableFuture<Void> releaseWaypoint = new CompletableFuture<>();
        IllegalStateException failure = new IllegalStateException("5xx 查询失败");
        when(client.topology(anyString(), any())).thenAnswer(call -> {
            Class<?> labels = call.getArgument(1);
            names.add(Thread.currentThread().getName());
            started.countDown();
            if (labels == WaypointPodLabels.class) {
                releaseWaypoint.get(20, TimeUnit.SECONDS);
                return List.of();
            }
            releaseOthers.get(20, TimeUnit.SECONDS);
            othersReady.countDown();
            if (labels == MeshErrorLabels.class && failErrors) {
                throw failure;
            }
            return List.of();
        });

        // 单独运行调用方，六路都进入客户端后才允许任何一路返回，避免把串行实现误判为并发。
        try (service; ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MeshTopologyResponse> result = caller.submit(() -> service.meshTopology("c1", null, 300));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                releaseOthers.complete(null);
                assertThat(othersReady.await(10, TimeUnit.SECONDS)).isTrue();
                // waypoint 尚未放行。通过阻塞分支判断入口是否保留错误或提前丢弃正常查询。
                int waitMillis = failErrors ? 2000 : 100;
                assertThatThrownBy(() -> result.get(waitMillis, TimeUnit.MILLISECONDS))
                        .isInstanceOf(failErrors ? ExecutionException.class : TimeoutException.class);
            } finally {
                releaseOthers.complete(null);
                releaseWaypoint.complete(null);
            }

            assertThat(names).hasSize(6).allSatisfy(name -> assertThat(name).startsWith("mesh-topology-"));
            if (failErrors) {
                assertThatThrownBy(() -> result.get(10, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(CompletionException.class)
                        .hasRootCause(failure);
            } else {
                assertThat(result.get(10, TimeUnit.SECONDS).getEdges()).isEmpty();
            }
        }
    }
}
