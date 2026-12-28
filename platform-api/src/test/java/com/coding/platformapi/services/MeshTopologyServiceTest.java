package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.metrics.MetricQuery;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.metrics.ThanosQueryClient;
import com.coding.platformapi.metrics.dto.MeshTopologyRequest;
import com.coding.platformapi.metrics.dto.MeshTopologyResponse;
import com.coding.platformapi.metrics.labels.MeshEdgeLabels;
import com.coding.platformapi.metrics.labels.MeshErrorLabels;
import com.coding.platformapi.metrics.labels.MeshLatencyLabels;
import com.coding.platformapi.metrics.labels.MetricLabels;
import com.coding.platformapi.metrics.labels.WaypointPodLabels;
import com.coding.platformapi.metrics.model.PromResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Date;
import java.util.List;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 用模拟的 Thanos 客户端验证六路拓扑查询的失败处理、边与节点合并和采集状态判断。
 */
class MeshTopologyServiceTest {

    private final K8sClusterMapper clusterMapper = mock(K8sClusterMapper.class);
    private final ThanosQueryClient client = mock(ThanosQueryClient.class);
    private final K8sClient resourceClient = mock(K8sClient.class);
    private final MetricsService svc = new MetricsService(clusterMapper, client, resourceClient);

    @AfterEach
    void stopTopologyWorkers() {
        svc.close();
    }

    private void cluster() {
        K8sCluster c = new K8sCluster();
        c.setClusterId("c1");
        c.setClusterName("prod");
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(c);
    }

    /** 即时查询的行：value = [ts, "val"]，没有 values。 */
    private static <T> PromResult<T> row(T labels, String value) {
        PromResult<T> r = new PromResult<>();
        r.setMetric(labels);
        r.setValue(List.of("1792200000", value));
        return r;
    }

    private static MeshEdgeLabels edgeLabels(String sNs, String s, String dNs, String d) {
        MeshEdgeLabels l = new MeshEdgeLabels();
        l.setSourceNamespace(sNs);
        l.setSourceWorkload(s);
        l.setDestinationNamespace(dNs);
        l.setDestinationWorkload(d);
        return l;
    }

    private static MeshErrorLabels errorLabels(String sNs, String s, String dNs, String d) {
        MeshErrorLabels l = new MeshErrorLabels();
        l.setSourceNamespace(sNs);
        l.setSourceWorkload(s);
        l.setDestinationNamespace(dNs);
        l.setDestinationWorkload(d);
        l.setResponseCode("500");
        return l;
    }

    private static MeshLatencyLabels latencyLabels(String sNs, String s, String dNs, String d) {
        MeshLatencyLabels l = new MeshLatencyLabels();
        l.setSourceNamespace(sNs);
        l.setSourceWorkload(s);
        l.setDestinationNamespace(dNs);
        l.setDestinationWorkload(d);
        l.setLe("100");
        return l;
    }

    private static PromResult<MetricLabels> sentinel(String value) {
        PromResult<MetricLabels> r = new PromResult<>();
        r.setMetric(new MetricLabels());
        r.setValue(List.of("1792200000", value));
        return r;
    }

    /** waypoint 名单查询的返回（默认空 = 没有 waypoint）。 */
    private List<PromResult<WaypointPodLabels>> waypointRows = List.of();

    private static PromResult<WaypointPodLabels> waypointPod(String ns, String pod) {
        WaypointPodLabels l = new WaypointPodLabels();
        l.setNamespace(ns);
        l.setPod(pod);
        return row(l, "13");
    }

    private void stub(List<PromResult<MeshEdgeLabels>> edges,
                      List<PromResult<MeshErrorLabels>> errors,
                      List<PromResult<MeshLatencyLabels>> latency,
                      List<PromResult<MetricLabels>> sentinel) {
        stub(edges, errors, latency, sentinel, List.of());
    }

    /**
     * 一个分发式的桩：Mockito 的 {@code argThat} 在连续注册多个同方法桩时会互相把对方的
     * 记录值（null 占位）当参数求值，所以六路查询统一按标签类型和 PromQL 分派。
     * L7 与 L4 用的是同一个标签类，需按指标名区分。
     */
    private void stub(List<PromResult<MeshEdgeLabels>> edges,
                      List<PromResult<MeshErrorLabels>> errors,
                      List<PromResult<MeshLatencyLabels>> latency,
                      List<PromResult<MetricLabels>> sentinel,
                      List<PromResult<MeshEdgeLabels>> l4Edges) {
        when(client.topology(anyString(), any())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            Class<?> type = inv.getArgument(1);
            if (type == MeshErrorLabels.class) {
                return errors;
            }
            if (type == MeshLatencyLabels.class) {
                return latency;
            }
            if (type == MeshEdgeLabels.class) {
                return sql.contains("istio_tcp_sent_bytes_total") ? l4Edges : edges;
            }
            if (type == MetricLabels.class) {
                return sentinel;
            }
            if (type == WaypointPodLabels.class) {
                return waypointRows;
            }
            return List.of();
        });
    }

    /** 默认窗口且不限定命名空间时，哨兵只传集群，waypoint 还需要时间窗。 */
    private String defaultQuery(MetricQuery query) {
        return switch (query) {
            case MESH_TOPOLOGY_SCRAPED -> query.sql().formatted("prod");
            case MESH_TOPOLOGY_WAYPOINTS -> query.sql().formatted("prod", "300s");
            default -> query.sql().formatted("prod", "", "300s");
        };
    }

    /** 精确替换一路响应，避免 L4 和 L7 共用标签类型时连带影响另一条查询。 */
    private IllegalStateException failQuery(MetricQuery query) {
        IllegalStateException failure = new IllegalStateException(query.name());
        doThrow(failure).when(client).topology(defaultQuery(query), query.labelType());
        return failure;
    }

    /** 只核对各查询参数和次数，异步任务的实际执行顺序由线程调度决定。 */
    private void verifyDefaultQueries() {
        for (MetricQuery query : List.of(MetricQuery.MESH_TOPOLOGY_EDGES, MetricQuery.MESH_TOPOLOGY_ERRORS,
                MetricQuery.MESH_TOPOLOGY_LATENCY, MetricQuery.MESH_TOPOLOGY_SCRAPED,
                MetricQuery.MESH_TOPOLOGY_L4_EDGES, MetricQuery.MESH_TOPOLOGY_WAYPOINTS)) {
            verify(client).topology(defaultQuery(query), query.labelType());
        }
        verifyNoMoreInteractions(client);
    }

    @Test
    void edgesBecomeNodesAndEdgesWithQps() {
        cluster();
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "2.5")),
                List.of(), List.of(), List.of(sentinel("8")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getWindowSeconds()).isEqualTo(300);
        assertThat(resp.getEdges()).singleElement().satisfies(e -> {
            assertThat(e.getSource()).isEqualTo("default/web");
            assertThat(e.getTarget()).isEqualTo("default/api");
            assertThat(e.getRps()).isEqualTo(2.5);
        });
        assertThat(resp.getNodes()).extracting(MeshTopologyResponse.MeshNode::getId)
                .containsExactlyInAnyOrder("default/web", "default/api");
    }

    @Test
    void theErrorRateIsErrorsOverTotal() {
        cluster();
        // 总量 10 rps、5xx 3 rps → 30%。⚠️ 分母是 rps（总量），不是 rps+errors。
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "10")),
                List.of(row(errorLabels("default", "web", "default", "api"), "3")),
                List.of(), List.of(sentinel("8")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).singleElement()
                .satisfies(e -> assertThat(e.getErrorRate()).isEqualTo(0.3));
    }

    @Test
    void aMissingErrorSeriesMeansZeroErrorsNotNoEdge() {
        cluster();
        // 有边、窗口内没有 5xx → errorRate 0，边仍然在
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).singleElement()
                .satisfies(e -> assertThat(e.getErrorRate()).isZero());
    }

    @Test
    void aMissingLatencySeriesMeansNullNotZero() {
        cluster();
        // ⚠️ p95 是 null 不是 0 —— 0 会被读成"延迟为 0ms"，那是假信息
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        assertThat(svc.meshTopology("c1", null, 300).getEdges()).singleElement()
                .satisfies(e -> assertThat(e.getP95Ms()).isNull());
    }

    @Test
    void aNaNLatencyFromAnIdleBucketIsAlsoNull() {
        cluster();
        // ⭐ 实测：窗口内没请求时 histogram_quantile 返回字符串 "NaN"（不是空序列）。
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "0")),
                List.of(), List.of(row(latencyLabels("default", "web", "default", "api"), "NaN")),
                List.of(sentinel("8")));

        assertThat(svc.meshTopology("c1", null, 300).getEdges()).singleElement()
                .satisfies(e -> assertThat(e.getP95Ms()).isNull());
    }

    @Test
    void aLatencyFailureDoesNotTakeDownTheWholeGraph() {
        cluster();
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));
        failQuery(MetricQuery.MESH_TOPOLOGY_LATENCY);

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).singleElement()
                .satisfies(e -> assertThat(e.getP95Ms()).isNull());
        verifyDefaultQueries();
    }

    /** 必需查询失败时传播原始原因，不能把查询失败当作空流量或未采集。 */
    @ParameterizedTest
    @EnumSource(value = MetricQuery.class, names = {
            "MESH_TOPOLOGY_EDGES", "MESH_TOPOLOGY_ERRORS", "MESH_TOPOLOGY_SCRAPED"})
    void mandatoryQueryFailurePropagatesWithoutWaitingForOptionalQueries(MetricQuery query) {
        cluster();
        stub(List.of(), List.of(), List.of(), List.of());
        IllegalStateException failure = failQuery(query);

        assertThatThrownBy(() -> svc.meshTopology("c1", null, 300))
                .isInstanceOf(CompletionException.class)
                .satisfies(error -> assertThat(error.getCause()).isSameAs(failure));
        // 失败后允许取消排队中的查询，只要求原失败确实由对应必需查询触发。
        verify(client).topology(defaultQuery(query), query.labelType());
    }

    @Test
    void failedL4QueryKeepsRequestMetricsAndWaypointNodes() {
        cluster();
        waypointRows = List.of(waypointPod("ps", "proxy-79b47b4479-4ttcv"));
        stub(List.of(row(edgeLabels("ps", "api", "ps", "proxy"), "4")),
                List.of(row(errorLabels("ps", "api", "ps", "proxy"), "1")),
                List.of(row(latencyLabels("ps", "api", "ps", "proxy"), "17")), List.of(sentinel("1")));
        failQuery(MetricQuery.MESH_TOPOLOGY_L4_EDGES);

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        verifyDefaultQueries();
        assertThat(resp.isMeshMetricsAvailable()).isTrue();
        assertThat(resp.getEdges()).singleElement().satisfies(edge -> {
            assertThat(edge.getLevel()).isEqualTo("L7");
            assertThat(edge.getRps()).isEqualTo(4);
            assertThat(edge.getErrorRate()).isEqualTo(0.25);
            assertThat(edge.getP95Ms()).isEqualTo(17.0);
            assertThat(edge.getBytesPerSec()).isNull();
        });
        assertThat(resp.getNodes()).filteredOn(MeshTopologyResponse.MeshNode::isWaypoint)
                .extracting(MeshTopologyResponse.MeshNode::getId).containsExactly("ps/proxy");
    }

    @Test
    void failedWaypointQueryKeepsL4HopsWithoutGuessingFromTheirNames() {
        cluster();
        stub(List.of(), List.of(), List.of(), List.of(sentinel("1")),
                List.of(row(edgeLabels("ps", "api", "ps", "ps-waypoint"), "500")));
        failQuery(MetricQuery.MESH_TOPOLOGY_WAYPOINTS);

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        verifyDefaultQueries();
        assertThat(resp.getEdges()).singleElement().satisfies(edge -> {
            assertThat(edge.getLevel()).isEqualTo("L4");
            assertThat(edge.getBytesPerSec()).isEqualTo(500.0);
            assertThat(edge.isWaypointHop()).isFalse();
        });
        assertThat(resp.getNodes()).noneMatch(MeshTopologyResponse.MeshNode::isWaypoint);
    }

    @Test
    void noSentinelMeansMetricsAreNotScraped() {
        cluster();
        stub(List.of(), List.of(), List.of(), List.of());

        assertThat(svc.meshTopology("c1", null, 300).isMeshMetricsAvailable()).isFalse();
    }

    @Test
    void anEmptyWindowWithASentinelIsStillScraped() {
        cluster();
        // ⭐ 这一条正是改名换判据的理由：「没接采集」与「接了但没调用」的主查询**都是空的**。
        stub(List.of(), List.of(), List.of(), List.of(sentinel("8")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.isMeshMetricsAvailable()).isTrue();
        assertThat(resp.getEdges()).isEmpty();
        assertThat(resp.getNodes()).isEmpty();
    }

    @Test
    void theSameWorkloadNameInTwoNamespacesStaysTwoNodes() {
        cluster();
        // ⚠️ 只按 workload 名做 id 会把这两个粘成一个节点
        stub(List.of(
                        row(edgeLabels("a", "web", "a", "api"), "1"),
                        row(edgeLabels("b", "web", "b", "api"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        assertThat(svc.meshTopology("c1", null, 300).getNodes())
                .extracting(MeshTopologyResponse.MeshNode::getId)
                .containsExactlyInAnyOrder("a/web", "a/api", "b/web", "b/api");
    }

    @Test
    void theGatewayIsFlaggedAsGateway() {
        cluster();
        stub(List.of(row(edgeLabels("istio-system", "external-gateway-istio", "default", "web"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getNodes()).filteredOn(n -> n.getId().equals("istio-system/external-gateway-istio"))
                .singleElement().satisfies(n -> assertThat(n.isGateway()).isTrue());
        assertThat(resp.getNodes()).filteredOn(n -> n.getId().equals("default/web"))
                .singleElement().satisfies(n -> assertThat(n.isGateway()).isFalse());
    }

    /** 集群不存在或已被删除时，在启动任何异步任务前拒绝请求。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unavailableClusterStopsBeforeQueryingMetrics(boolean deleted) {
        if (deleted) {
            K8sCluster cluster = new K8sCluster();
            cluster.setDeletedAt(new Date(1L));
            when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster);
        }
        assertThatThrownBy(() -> svc.meshTopology("c1", null, 300))
                .isInstanceOf(CloudPlatformException.class)
                .hasFieldOrPropertyWithValue("code", EnumResponseType.CLUSTER_NOT_EXIST.getCode());
        verifyNoInteractions(client);
    }

    @Test
    void theNamespaceFilterIsPassedThrough() {
        cluster();
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        svc.meshTopology("c1", "default", 600);

        // 仅保留两个端点都在当前命名空间的边，四种边指标必须使用相同过滤条件和窗口。
        verify(client).topology(argThat(s -> s.contains("istio_requests_total")
                        && s.contains("cluster_name=\"prod\"")
                        && s.contains("source_workload_namespace=\"default\"")
                        && s.contains("destination_workload_namespace=\"default\"")
                        && s.contains("[600s]")),
                eq(MeshEdgeLabels.class));
        String filters = ",source_workload_namespace=\"default\",destination_workload_namespace=\"default\"";
        for (MetricQuery query : List.of(MetricQuery.MESH_TOPOLOGY_ERRORS, MetricQuery.MESH_TOPOLOGY_LATENCY,
                MetricQuery.MESH_TOPOLOGY_L4_EDGES)) {
            verify(client).topology(query.sql().formatted("prod", filters, "600s"), query.labelType());
        }
        // 采集状态按集群判断，waypoint 可以跨命名空间代理，都不使用上面的过滤片段。
        verify(client).topology(MetricQuery.MESH_TOPOLOGY_SCRAPED.sql().formatted("prod"), MetricLabels.class);
        verify(client).topology(MetricQuery.MESH_TOPOLOGY_WAYPOINTS.sql().formatted("prod", "600s"),
                WaypointPodLabels.class);
        verifyNoMoreInteractions(client);
    }

    @Test
    void omittedWindowUsesFiveMinutes() {
        cluster();
        stub(List.of(), List.of(), List.of(), List.of(sentinel("8")));
        MeshTopologyRequest request = new MeshTopologyRequest();
        request.setClusterId("c1");
        svc.meshTopology(request);

        verify(client).topology(argThat(s -> s.contains("istio_requests_total") && s.contains("[300s]")),
                eq(MeshEdgeLabels.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void nonPositiveWindowUsesFiveMinutesInQueriesAndResponse(int window) {
        cluster();
        stub(List.of(), List.of(), List.of(), List.of());

        MeshTopologyResponse resp = svc.meshTopology("c1", "  ", window);

        verifyDefaultQueries();
        assertThat(resp.getWindowSeconds()).isEqualTo(300);
    }

    @Test
    void noNamespaceMeansNoNamespaceFilter() {
        cluster();
        stub(List.of(row(edgeLabels("default", "web", "default", "api"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        svc.meshTopology("c1", null, 300);

        verify(client).topology(argThat(s -> s.contains("istio_requests_total")
                        && !s.contains("source_workload_namespace=\"")
                        && !s.contains("destination_workload_namespace=\"")
                        && s.contains("[300s]")),
                eq(MeshEdgeLabels.class));
    }

    @Test
    void anL4OnlyEdgeKeepsItsBytesAndDoesNotInventQps() {
        cluster();
        // L4 只有连接与字节：没有错误率、没有请求延迟，QPS 也不该硬编码成有意义的数
        stub(List.of(), List.of(), List.of(), List.of(sentinel("8")),
                List.of(row(edgeLabels("default", "movie", "default", "mysql"), "7933.4")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo("L4");
            assertThat(e.getBytesPerSec()).isEqualTo(7933.4);
            assertThat(e.getRps()).isZero();
            assertThat(e.getP95Ms()).isNull();
        });
        assertThat(resp.getNodes()).hasSize(2);
    }

    @Test
    void anL7EdgeCarriesTheBytesOfTheSamePairAndIsNotDrawnTwice() {
        cluster();
        // 同一对端点两层都有 → 只出一条 L7 边，字节数附在它上面（不重复画两条）
        stub(List.of(row(edgeLabels("default", "movie", "default", "mysql"), "2")),
                List.of(), List.of(), List.of(sentinel("8")),
                List.of(row(edgeLabels("default", "movie", "default", "mysql"), "100")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo("L7");
            assertThat(e.getRps()).isEqualTo(2);
            assertThat(e.getBytesPerSec()).isEqualTo(100);
        });
    }

    @Test
    void theUnknownWorkloadIsNotDrawnAsANode() {
        cluster();
        // Istio 解析不到目标时给 destination_workload="unknown"，把它当节点画出来只会让人困惑
        stub(List.of(row(edgeLabels("istio-system", "external-gateway-istio", "default", "unknown"), "1")),
                List.of(), List.of(), List.of(sentinel("8")),
                List.of(row(edgeLabels("istio-system", "external-gateway-istio", "default", "unknown"), "10")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).isEmpty();
        assertThat(resp.getNodes()).isEmpty();
    }

    /** 同一方向的流量和错误量累加，分位数只取最后一个有效样本。 */
    @Test
    void duplicatePairsSumRatesAndBytesButKeepLastValidLatency() {
        cluster();
        MeshEdgeLabels pair = edgeLabels("ps", "web", "ps", "api");
        MeshErrorLabels errors = errorLabels("ps", "web", "ps", "api");
        MeshLatencyLabels latency = latencyLabels("ps", "web", "ps", "api");
        stub(List.of(row(pair, "5"), row(pair, "7"), row(pair, "NaN")),
                List.of(row(errors, "1"), row(errors, "2"), row(errors, "+Inf")),
                List.of(row(latency, "7"), row(latency, "19"), row(latency, "NaN")),
                List.of(sentinel("0"), sentinel("1")),
                List.of(row(pair, "100"), row(pair, "24"), row(pair, "-Infinity")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.isMeshMetricsAvailable()).isTrue();
        assertThat(resp.getEdges()).singleElement().satisfies(edge -> {
            assertThat(edge.getRps()).isEqualTo(12);
            assertThat(edge.getErrorRate()).isEqualTo(0.25);
            assertThat(edge.getP95Ms()).isEqualTo(19.0);
            assertThat(edge.getBytesPerSec()).isEqualTo(124.0);
        });
    }

    /** 标签不完整或数值不可用的样本不能产生节点，缺少命名空间时仍沿用占位前缀。 */
    @Test
    void incompleteSamplesDoNotCreatePhantomEdges() {
        cluster();
        MeshEdgeLabels pair = edgeLabels("ps", "web", "ps", "api");
        PromResult<MeshEdgeLabels> incomplete = row(pair, "1");
        incomplete.setValue(List.of("1792200000"));
        stub(List.of(row(null, "4"), row(edgeLabels("ps", " ", "ps", "api"), "3"),
                        incomplete, row(pair, "无效"), row(pair, "Infinity")),
                List.of(row(errorLabels("ps", "web", "ps", "api"), "1")),
                List.of(row(latencyLabels("ps", "web", "ps", "api"), "8")),
                List.of(sentinel("NaN"), sentinel("0")),
                List.of(row(edgeLabels(null, "worker", "ps", "db"), "64")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.isMeshMetricsAvailable()).isFalse();
        assertThat(resp.getEdges()).singleElement().satisfies(edge -> assertThat(edge.getLevel()).isEqualTo("L4"));
        assertThat(resp.getNodes()).extracting(MeshTopologyResponse.MeshNode::getId)
                .containsExactly("unknown/worker", "ps/db");
    }

    /** L7 边按首次出现顺序在前，反向 L4 单独保留，节点按边两端首次出现的顺序去重。 */
    @Test
    void mixedDirectionsKeepEdgeAndNodeOrderEvenWithZeroRequests() {
        cluster();
        MeshEdgeLabels forward = edgeLabels("ps", "web", "ps", "api");
        MeshEdgeLabels reverse = edgeLabels("ps", "api", "ps", "web");
        stub(List.of(row(forward, "0"), row(edgeLabels("ps", "ui", "ps", "web"), "2")),
                List.of(row(errorLabels("ps", "web", "ps", "api"), "1")), List.of(), List.of(sentinel("1")),
                List.of(row(reverse, "9"), row(forward, "12"), row(edgeLabels("ps", "api", "ps", "db"), "4")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges())
                .extracting(edge -> edge.getSource() + ">" + edge.getTarget() + ":" + edge.getLevel())
                .containsExactly("ps/web>ps/api:L7", "ps/ui>ps/web:L7", "ps/api>ps/web:L4", "ps/api>ps/db:L4");
        assertThat(resp.getEdges()).extracting(MeshTopologyResponse.MeshEdge::getBytesPerSec)
                .containsExactly(12.0, null, 9.0, 4.0);
        assertThat(resp.getEdges().getFirst().getErrorRate()).isZero();
        assertThat(resp.getNodes()).extracting(MeshTopologyResponse.MeshNode::getId)
                .containsExactly("ps/web", "ps/api", "ps/ui", "ps/db");
    }

    @Test
    void ztunnelHopsThroughAWaypointAreFlaggedAndTheRealCallStaysUnflagged() {
        cluster();
        // 2026-11-09 真集群形状：api→k8s-server 经 waypoint，ztunnel 记成两段 L4 中转；waypoint 记 L7 真实两端
        waypointRows = List.of(waypointPod("ps", "ps-waypoint-79b47b4479-4ttcv"));
        stub(List.of(row(edgeLabels("ps", "api", "ps", "k8s-server"), "3")),
                List.of(), List.of(), List.of(sentinel("8")),
                List.of(row(edgeLabels("ps", "api", "ps", "ps-waypoint"), "500"),
                        row(edgeLabels("ps", "ps-waypoint", "ps", "k8s-server"), "480"),
                        row(edgeLabels("ps", "api", "ps", "redis"), "120")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        // 中转边照样返回（「显示 waypoint」时要画），但打上标记；真实调用与普通 L4 不带标记
        assertThat(resp.getEdges()).extracting(e -> e.getSource() + ">" + e.getTarget() + ":" + e.getLevel() + ":" + e.isWaypointHop())
                .containsExactlyInAnyOrder(
                        "ps/api>ps/k8s-server:L7:false",
                        "ps/api>ps/ps-waypoint:L4:true",
                        "ps/ps-waypoint>ps/k8s-server:L4:true",
                        "ps/api>ps/redis:L4:false");
        assertThat(resp.getNodes()).filteredOn(MeshTopologyResponse.MeshNode::isWaypoint)
                .extracting(MeshTopologyResponse.MeshNode::getId).containsExactly("ps/ps-waypoint");
    }

    @Test
    void withoutAWaypointListHopsAreKeptAsBefore() {
        cluster();
        // 查询成功但没有 waypoint 样本时，保留中转边，不靠名字猜 waypoint。
        stub(List.of(), List.of(), List.of(), List.of(sentinel("8")),
                List.of(row(edgeLabels("ps", "api", "ps", "ps-waypoint"), "500")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getEdges()).singleElement().satisfies(e -> assertThat(e.isWaypointHop()).isFalse());
        assertThat(resp.getNodes()).noneMatch(MeshTopologyResponse.MeshNode::isWaypoint);
    }

    @Test
    void aWaypointThatIsStillOnAnL7EdgeIsFlagged() {
        cluster();
        waypointRows = List.of(waypointPod("ps", "ps-waypoint-79b47b4479-4ttcv"));
        stub(List.of(row(edgeLabels("ps", "probe", "ps", "ps-waypoint"), "1")),
                List.of(), List.of(), List.of(sentinel("8")));

        MeshTopologyResponse resp = svc.meshTopology("c1", null, 300);

        assertThat(resp.getNodes()).filteredOn(MeshTopologyResponse.MeshNode::isWaypoint)
                .extracting(MeshTopologyResponse.MeshNode::getId).containsExactly("ps/ps-waypoint");
    }
}
