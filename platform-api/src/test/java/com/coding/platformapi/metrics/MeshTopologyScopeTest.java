package com.coding.platformapi.metrics;

import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.metrics.dto.MeshTopologyResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 在 HTTP 边界核对六路并行查询实际携带的身份范围，覆盖租户模板改写和平台原始查询。 */
class MeshTopologyScopeTest {
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final Queue<String> queries = new ConcurrentLinkedQueue<>();
    private final Queue<String> forms = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private MetricsService service;

    @BeforeEach
    void startThanos() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/query", this::respond);
        server.start();

        K8sClusterMapper clusters = mock();
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterName("prod");
        when(clusters.selectByPrimaryKey("c1")).thenReturn(cluster);
        // 让工作线程从实际的 SecurityContext 取身份，遗漏上下文传递时无法生成租户查询。
        AuthContext auth = new AuthContext(JsonMapper.builder().build(), "data");
        TenantMetricScope scope = new TenantMetricScope(auth, allocations);
        ThanosQueryClient client = new ThanosQueryClient("http://127.0.0.1:" + server.getAddress().getPort(), scope);
        service = new MetricsService(clusters, client, mock(K8sClient.class));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        service.close();
        if (server != null) {
            server.stop(0);
        }
    }

    /** alpha 仅有窗口内的 L4 样本，idle 有零流量序列，beta 没有可见序列。 */
    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            forms.add(form);
            String encoded = Arrays.stream(form.split("&")).filter(field -> field.startsWith("query="))
                    .findFirst().orElseThrow().substring("query=".length());
            String query = URLDecoder.decode(encoded, StandardCharsets.UTF_8);
            queries.add(query);
            String result = "";
            if (query.startsWith("count(istio_build{")
                    || query.startsWith("count({") && query.contains("prod/idle/i")) {
                result = """
                        {"metric":{},"value":[1,"1"]}
                        """;
            } else if (query.contains("rate(platform_edge:istio_tcp_sent_bytes_total{")
                    && query.contains("prod/alpha/a")) {
                result = """
                        {"metric":{"source_workload_namespace":"alpha","source_workload":"web",
                         "destination_workload_namespace":"alpha","destination_workload":"db"},"value":[1,"64"]}
                        """;
            }
            byte[] body = """
                    {"status":"success","data":{"resultType":"vector","result":[%s]}}
                    """.formatted(result).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    /** 同一账号切换租户时更换整个上下文，平台角色仅由认证授权项提供。 */
    private void authenticate(String tenant) {
        Map<String, Object> data = tenant == null ? Map.of("username", "alice")
                : Map.of("username", "alice", "tenantInfo", Map.of("tenantId", tenant));
        Jwt jwt = Jwt.withTokenValue("test").header("alg", "none").claim("data", data).build();
        List<SimpleGrantedAuthority> roles = tenant == null
                ? List.of(new SimpleGrantedAuthority(
                        PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX + "admin"))
                : List.of();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new JwtAuthenticationToken(jwt, roles));
        SecurityContextHolder.setContext(context);
    }

    private PlatformTenantNamespace allocation(String namespace, String id) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setClusterName("prod");
        row.setNamespace(namespace);
        row.setId(id);
        row.setNamespaceUid("uid-" + id);
        return row;
    }

    /** 当前时刻无序列但窗口内有可见的 L4 样本时仍可展示，换租户后不能复用上一租户的状态。 */
    @Test
    void tenantQueriesScopeBothEndsAndRecognizeVisibleL4Traffic() {
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(allocation("alpha", "a")));
        when(allocations.listActiveByTenant("t2")).thenReturn(List.of(allocation("beta", "b")));
        authenticate("t1");

        MeshTopologyResponse first = service.meshTopology("c1", null, 300);

        assertTenantQueries(queries, "prod/alpha/a");
        assertThat(first.isMeshMetricsAvailable()).isTrue();
        assertThat(first.getEdges()).singleElement().satisfies(edge -> {
            assertThat(edge.getLevel()).isEqualTo("L4");
            assertThat(edge.getSource()).isEqualTo("alpha/web");
            assertThat(edge.getTarget()).isEqualTo("alpha/db");
            assertThat(edge.getBytesPerSec()).isEqualTo(64.0);
        });

        // 首次调用等六个响应全部返回后才结束，下一批请求独立核对，不依赖到达次序。
        queries.clear();
        authenticate("t2");
        MeshTopologyResponse second = service.meshTopology("c1", null, 300);

        assertTenantQueries(queries, "prod/beta/b");
        assertThat(second.getEdges()).isEmpty();
        assertThat(second.getNodes()).isEmpty();
        assertThat(second.isMeshMetricsAvailable()).isFalse();
    }

    /** 可见序列仍在采集但窗口中没有流量，不能显示未采集。 */
    @Test
    void zeroTrafficWithVisibleSeriesStillReportsCollection() {
        when(allocations.listActiveByTenant("t3")).thenReturn(List.of(allocation("idle", "i")));
        authenticate("t3");
        MeshTopologyResponse response = service.meshTopology("c1", null, 300);
        assertThat(response.isMeshMetricsAvailable()).isTrue();
        assertThat(response.getEdges()).isEmpty();
        assertTenantQueries(queries, "prod/idle/i");
    }

    /** 两个租户同时查同一集群，以不同窗口核对各自请求和返回的边没有混用。 */
    @Test
    void simultaneousTenantsKeepTheirOwnScopeAcrossAllQueries() throws Exception {
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(allocation("alpha", "a")));
        when(allocations.listActiveByTenant("t2")).thenReturn(List.of(allocation("beta", "b")));
        CyclicBarrier ready = new CyclicBarrier(2);
        // 只创建两个调用方，两次请求共用服务和客户端，各自持有独立的安全上下文。
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MeshTopologyResponse> first = callers.submit(() -> queryAs("t1", 300, ready));
            Future<MeshTopologyResponse> second = callers.submit(() -> queryAs("t2", 600, ready));
            assertThat(first.get(15, TimeUnit.SECONDS).getEdges()).hasSize(1);
            assertThat(second.get(15, TimeUnit.SECONDS).getEdges()).isEmpty();
        }

        assertThat(queries).hasSize(12);
        assertWindowAndScope("prod/alpha/a", "[300s]");
        assertWindowAndScope("prod/beta/b", "[600s]");
    }

    private MeshTopologyResponse queryAs(String tenant, int window, CyclicBarrier ready) throws Exception {
        authenticate(tenant);
        try {
            ready.await(10, TimeUnit.SECONDS);
            return service.meshTopology("c1", null, window);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void assertWindowAndScope(String scope, String window) {
        List<String> scoped = queries.stream().filter(query -> query.contains(scope)).toList();
        assertTenantQueries(scoped, scope);
        // 租户哨兵只统计当前序列，另五条查询均应携带发起方的时间窗。
        assertThat(scoped).filteredOn(query -> !query.startsWith("count("))
                .hasSize(5).allSatisfy(query -> assertThat(query).contains(window));
    }

    private void assertTenantQueries(Collection<String> requests, String scope) {
        assertThat(requests).allSatisfy(query -> assertThat(query).contains("cluster_name=\"prod\"",
                "platform_scope=~\"" + scope + "\"", "platform_source_scope=~\"" + scope + "\""));
        // 独立核对四条业务查询、租户哨兵和 waypoint 匿名选择器，不能用重复请求凑齐数量。
        assertThat(requests).satisfiesExactlyInAnyOrder(
                q -> assertThat(q).contains("rate(platform_edge:istio_requests_total{").doesNotContain("response_code"),
                q -> assertThat(q).contains("rate(platform_edge:istio_requests_total{", "response_code=~\"5..\""),
                q -> assertThat(q).contains("rate(platform_edge:istio_request_duration_milliseconds_bucket{"),
                q -> assertThat(q).contains("rate(platform_edge:istio_tcp_sent_bytes_total{"),
                q -> assertThat(q).startsWith("count({")
                        .contains("__name__=~\"platform_edge:istio_requests_total|platform_edge:istio_tcp_sent_bytes_total\""),
                q -> assertThat(q).contains(
                        "__name__=~\"platform_edge:istio_requests_total|platform_edge:istio_tcp_sent_bytes_total\"",
                        "reporter=\"waypoint\""));
    }

    /** 平台按集群查询原始指标，采集状态独立于当前窗口是否有流量。 */
    @Test
    void platformQueriesRawMetricsWithoutAllocationLookup() {
        authenticate(null);

        MeshTopologyResponse topology = service.meshTopology("c1", null, 300);

        assertThat(topology.isMeshMetricsAvailable()).isTrue();
        assertThat(topology.getEdges()).isEmpty();
        assertThat(queries).containsExactlyInAnyOrder(
                MetricQuery.MESH_TOPOLOGY_EDGES.sql().formatted("prod", "", "300s"),
                MetricQuery.MESH_TOPOLOGY_ERRORS.sql().formatted("prod", "", "300s"),
                MetricQuery.MESH_TOPOLOGY_LATENCY.sql().formatted("prod", "", "300s"),
                MetricQuery.MESH_TOPOLOGY_L4_EDGES.sql().formatted("prod", "", "300s"),
                MetricQuery.MESH_TOPOLOGY_SCRAPED.sql().formatted("prod"),
                MetricQuery.MESH_TOPOLOGY_WAYPOINTS.sql().formatted("prod", "300s"));
        assertThat(forms).hasSize(6).allSatisfy(form -> assertThat(form).contains("timeout=6s", "partial_response=true"));
        verifyNoInteractions(allocations);
    }

    /** 缺少空间 UID 时不能退回集群原始序列，允许降级的查询也不能发出请求。 */
    @Test
    void incompleteAllocationRejectsBeforeAnyHttpRequest() {
        PlatformTenantNamespace incomplete = allocation("alpha", "a");
        incomplete.setNamespaceUid(null);
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(incomplete));
        authenticate("t1");

        assertThatThrownBy(() -> service.meshTopology("c1", null, 300))
                .isInstanceOf(CompletionException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("没有可查询的有效空间分配");
        assertThat(queries).isEmpty();
    }
}
