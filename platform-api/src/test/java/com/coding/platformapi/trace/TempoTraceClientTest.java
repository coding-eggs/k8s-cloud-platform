package com.coding.platformapi.trace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 验证链路查询条件到 TraceQL 请求的转换。 */
class TempoTraceClientTest {

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final TempoTraceClient client = new TempoTraceClient(builder.build(), "http://tempo:3200");

    @Test
    void searchBuildsATraceQlQueryWithClusterAndService() {
        server.expect(request -> {
                    assertThat(request.getURI().getPath()).isEqualTo("/api/search");
                    String query = request.getURI().getQuery();
                    assertThat(query).contains("resource.cluster.name").contains("coding-cluster")
                            .contains("resource.service.name").contains("movie")
                            .contains("limit=20");
                })
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","rootServiceName":"movie",
                        "rootTraceName":"GET /","startTimeUnixNano":"1","durationMs":12}]}
                        """, MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setClusterName("coding-cluster");
        req.setServiceName("movie");
        req.setStart(1000L);
        req.setEnd(2000L);

        List<TraceSummaryDTO> out = client.search(req);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getTraceId()).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        assertThat(out.get(0).getRootService()).isEqualTo("movie");
        assertThat(out.get(0).getDurationMs()).isEqualTo(12);
        server.verify();
    }

    @Test
    void traceDetailFlattensOtlpResourceAttributes() {
        String json = """
                {"batches":[{"resource":{"attributes":[
                  {"key":"service.name","value":{"stringValue":"movie"}},
                  {"key":"cluster.name","value":{"stringValue":"coding-cluster"}},
                  {"key":"k8s.namespace.name","value":{"stringValue":"default"}}]},
                  "scopeSpans":[{"spans":[{
                    "spanId":"s1","parentSpanId":"","name":"GET /",
                    "startTimeUnixNano":"1000000000","endTimeUnixNano":"5000000000",
                    "attributes":[{"key":"http.method","value":{"stringValue":"GET"}}],
                    "status":{"code":"STATUS_CODE_OK"}}]}]}]}
                """;
        server.expect(request -> assertThat(request.getURI().getPath()).isEqualTo("/api/traces/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));

        TraceDetailDTO out = client.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");

        assertThat(out.getSpans()).hasSize(1);
        SpanDTO span = out.getSpans().get(0);
        assertThat(span.getServiceName()).isEqualTo("movie");
        assertThat(span.getClusterName()).isEqualTo("coding-cluster");
        assertThat(span.getNamespace()).isEqualTo("default");
        assertThat(span.getDurationMs()).isEqualTo(4000);
        assertThat(span.getAttributes()).containsEntry("http.method", "GET");
        server.verify();
    }

    @Test
    void itAlsoAcceptsTheOtelResourceSpansShape() {
        String json = """
                {"resourceSpans":[{"resource":{"attributes":[
                  {"key":"service.name","value":{"stringValue":"web"}}]},
                  "scopeSpans":[{"spans":[{
                    "spanId":"s2","name":"GET /x",
                    "startTimeUnixNano":"1000000000","endTimeUnixNano":"2000000000"}]}]}]}
                """;
        server.expect(request -> assertThat(request.getURI().getPath()).isEqualTo("/api/traces/dddddddddddddddddddddddddddddddd"))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));

        TraceDetailDTO out = client.get("dddddddddddddddddddddddddddddddd");

        assertThat(out.getSpans()).hasSize(1);
        assertThat(out.getSpans().get(0).getServiceName()).isEqualTo("web");
        assertThat(out.getSpans().get(0).getDurationMs()).isEqualTo(1000);
    }

    @Test
    void servicesComeFromTempoTagValuesFilteredByCluster() {
        server.expect(request -> {
                    assertThat(request.getURI().getPath())
                            .isEqualTo("/api/v2/search/tag/resource.service.name/values");
                    String query = request.getURI().getQuery();
                    assertThat(query).contains("resource.cluster.name").contains("coding-cluster");
                })
                .andRespond(withSuccess("""
                        {"tagValues":[{"type":"string","value":"movie"},{"type":"string","value":"order"}]}
                        """, MediaType.APPLICATION_JSON));

        List<String> out = client.serviceNames("coding-cluster", 1000L, 2000L);

        assertThat(out).containsExactly("movie", "order");
        server.verify();
    }

    @Test
    void searchAddsErrorAndDurationFiltersToTraceQl() {
        server.expect(request -> {
                    String query = URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            StandardCharsets.UTF_8);
                    assertThat(query).contains("status = error").contains("duration >= 1000ms");
                })
                .andRespond(withSuccess("{\"traces\":[]}", MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setErrorsOnly(true);
        req.setMinDurationMs(1000);
        req.setStart(1000L);
        req.setEnd(2000L);

        client.search(req);

        server.verify();
    }

    @Test
    void durationAndCountsFallBackToTheTempoSearchShape() {
        // 部分 Tempo 版本的 /api/search 没有顶层 durationMs —— 用根 span 的 durationNanos，
        // 服务数/span 数从 serviceStats 汇总
        server.expect(request -> { })
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        "rootServiceName":"movie","rootTraceName":"GET /","startTimeUnixNano":"1000000000",
                        "spanSet":{"spans":[{"durationNanos":"1500000000"}]},
                        "serviceStats":{"movie":{"spanCount":3},"db":{"spanCount":2}}}]}
                        """, MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setStart(1000L);
        req.setEnd(2000L);

        List<TraceSummaryDTO> out = client.search(req);

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getDurationMs()).isEqualTo(1500);
        assertThat(out.get(0).getServiceCount()).isEqualTo(2);
        assertThat(out.get(0).getSpanCount()).isEqualTo(5);
    }

    @Test
    void aMissingTraceSaysItWasNotSampledOrExpired() {
        // 日志里的 traceId 可能来自未采样的请求 —— Tempo 没有它就是 404，
        // 这跟「Tempo 挂了」是两回事，提示要能区分。
        server.expect(request -> assertThat(request.getURI().getPath())
                        .isEqualTo("/api/traces/eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.get("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(10051);
                    assertThat(error.getMsg()).isEqualTo(EnumResponseType.TRACE_NOT_FOUND.getMsg());
                })
                .hasMessageContaining("未被链路采样")
                .hasMessageContaining("保留期");
    }

    @Test
    void tempoOutageAndMissingSearchEndpointAreNotMissingTraces() {
        server.expect(request -> assertThat(request.getURI().getPath()).startsWith("/api/traces/"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(request -> assertThat(request.getURI().getPath()).isEqualTo("/api/search"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.get("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(5000))
                .hasMessageContaining("HTTP 503");
        assertThatThrownBy(() -> client.search(new TraceSearchRequest()))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(5000))
                .hasMessageContaining("HTTP 404");
        server.verify();
    }

    @Test
    void tenantScopesMatchExactAllocationTuples() {
        server.expect(request -> {
                    String query = URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            StandardCharsets.UTF_8);
                    assertThat(query)
                            .contains("(resource.cluster.name = \"coding-cluster\""
                                    + " && resource.k8s.namespace.name = \"movie-ns\""
                                    + " && resource.platform.allocation.id = \"alloc-movie-ns\")")
                            .contains("resource.platform.allocation.id = \"alloc-shared\"")
                            .contains("resource.platform.allocation.id = \"alloc-solo\"");
                })
                .andRespond(withSuccess("{\"traces\":[]}", MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setStart(1000L);
        req.setEnd(2000L);
        client.search(req, List.of(
                new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns"),
                new TraceScope("coding-cluster", "shared", "alloc-shared"),
                new TraceScope("other-cluster", "solo", "alloc-solo")));

        server.verify();
    }

    @Test
    void selectedSpaceWithMixedFiltersOnlyQueriesItsOwnAllocation() {
        ArrayList<TraceScope> scopes = new ArrayList<>(IntStream.range(0, 20)
                .mapToObj(i -> new TraceScope("coding-cluster", "team-" + i, "unrelated-" + i))
                .toList());
        scopes.add(new TraceScope("coding-cluster", "monitor", "other-cluster"));
        scopes.add(new TraceScope("test-work-cluster", "monitor", "chosen"));
        TraceSearchRequest req = new TraceSearchRequest();
        req.setClusterName("test-work-cluster");
        req.setNamespace("monitor");
        req.setServiceName("api");
        req.setErrorsOnly(true);
        req.setMinDurationMs(100);

        server.expect(request -> assertThat(request.getURI().getQuery())
                        .contains("resource.cluster.name = \"test-work-cluster\"",
                                "resource.k8s.namespace.name = \"monitor\"",
                                "resource.platform.allocation.id = \"chosen\"",
                                "resource.service.name = \"api\"", "status = error", "duration >= 100ms",
                                "| select(resource.service.name, name)")
                        .doesNotContain("unrelated-", "other-cluster", "coding-cluster"))
                .andRespond(withSuccess("{\"traces\":[]}", MediaType.APPLICATION_JSON));

        assertThat(client.search(req, scopes)).isEmpty();
        server.verify();
    }

    @Test
    void emptyIntersectionNeverRunsAnUnscopedQuery() {
        List<TraceScope> scopes =
                List.of(new TraceScope("a", "monitor", "first"), new TraceScope("b", "app", "second"));
        TraceSearchRequest req = new TraceSearchRequest();
        req.setClusterName("a");
        req.setNamespace("app");

        assertThat(client.search(req, scopes)).isEmpty();
        assertThat(client.serviceNames("a", "app", 1000L, 2000L, scopes)).isEmpty();
        server.verify();
    }

    @Test
    void serviceTagsAndFallbackExcludeOtherClustersAndNamespaces() {
        List<TraceScope> scopes = List.of(new TraceScope("coding", "platform-system", "platform-id"),
                new TraceScope("coding", "monitor", "monitor-id"),
                new TraceScope("work", "monitor", "work-id"));
        for (String path : List.of("/api/v2/search/tag/resource.service.name/values", "/api/search")) {
            server.expect(request -> {
                assertThat(request.getURI().getPath()).isEqualTo(path);
                assertThat(request.getURI().getQuery())
                        .contains("resource.cluster.name = \"work\"", "resource.k8s.namespace.name = \"monitor\"",
                                "resource.platform.allocation.id = \"work-id\"")
                        .doesNotContain("platform-system", "monitor-id", "platform-id");
            }).andRespond(withSuccess(path.endsWith("values") ? "{\"tagValues\":[]}" : "{\"traces\":[]}",
                    MediaType.APPLICATION_JSON));
        }

        assertThat(client.serviceNames("work", "monitor", 1000L, 2000L, scopes)).isEmpty();
        server.verify();
    }

    @Test
    void namespaceOnlyServiceOptionsUseMatchedSpansAcrossAllowedClusters() {
        List<TraceScope> scopes = List.of(new TraceScope("a", "monitor", "first"), new TraceScope("b", "monitor", "second"),
                new TraceScope("b", "app", "unrelated"));
        server.expect(request -> {
            assertThat(request.getURI().getPath()).isEqualTo("/api/search");
            assertThat(request.getURI().getQuery())
                    .contains("\"first\"", "\"second\"", "| select(resource.service.name)")
                    .doesNotContain("unrelated");
        }).andRespond(withSuccess("""
                {"traces":[{"rootServiceName":"private","spanSets":[{"spans":[
                  {"attributes":[{"key":"service.name","value":{"stringValue":"metrics"}}]},
                  {"attributes":[{"key":"service.name","value":{"stringValue":"exporter"}}]}
                ]}]}]}
                """, MediaType.APPLICATION_JSON));

        assertThat(client.serviceNames(null, "monitor", 1000L, 2000L, scopes))
                .containsExactly("exporter", "metrics");
        server.verify();
    }

    @Test
    void utf8BudgetIncludesEscapesAndProjectionAndPreservesEverySelectedAllocation() {
        ArrayList<TraceScope> scopes = new ArrayList<>(IntStream.range(0, 22)
                .mapToObj(i -> new TraceScope("a", "ns-" + i, "allocation-" + i)).toList());
        scopes.add(new TraceScope("b", "ns-0", "other-cluster"));
        TraceSearchRequest req = new TraceSearchRequest();
        req.setClusterName("a");
        // 前五条分配连同筛选条件不到 1000 字节，追加 select 后超过 1024 字节。
        req.setServiceName("服务".repeat(54) + "\"v2\"");
        ArrayList<String> sent = new ArrayList<String>();
        server.expect(ExpectedCount.manyTimes(), request -> {
            String params = request.getURI().getQuery();
            String query = params.substring("q=".length(), params.indexOf("&start="));
            assertThat(query).endsWith(" | select(resource.service.name, name)")
                    .contains("\\\"v2\\\"").doesNotContain("other-cluster");
            assertThat(query.getBytes(StandardCharsets.UTF_8).length).isLessThan(1024);
            sent.add(query);
        }).andRespond(withSuccess("{\"traces\":[]}", MediaType.APPLICATION_JSON));

        client.search(req, scopes);
        String combined = String.join("\n", sent);
        for (int i = 0; i < 22; i++) {
            assertThat(combined).containsOnlyOnce("resource.platform.allocation.id = \"allocation-" + i + "\"");
        }
        server.verify();
    }

    @Test
    void oversizedSingleQueryFailsValidationWithoutDroppingScopeOrFilters() {
        TraceSearchRequest req = new TraceSearchRequest();
        req.setServiceName("长".repeat(350));
        assertThatThrownBy(() -> client.search(req, List.of(new TraceScope("a", "monitor", "first"))))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(EnumResponseType.BEAN_VALIDATION_EXCEPTION.getCode()));
        server.verify();
    }

    @Test
    void tenantSummaryUsesTheMatchedSpanEvenWhenAnotherTenantOwnsTheRoot() {
        server.expect(request -> assertThat(request.getURI().getQuery())
                        .contains("select(resource.service.name, name)"))
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                          "rootServiceName":"private-root","rootTraceName":"GET /private","durationMs":110,
                          "serviceStats":{"private-root":{"spanCount":1},"movie":{"spanCount":1}},
                          "spanSets":[{"matched":1,"spans":[{
                            "name":"GET /movies","startTimeUnixNano":"1000000000","durationNanos":"15000000",
                            "attributes":[{"key":"service.name","value":{"stringValue":"movie"}}]
                          }]}]}]}
                        """, MediaType.APPLICATION_JSON));

        List<TraceSummaryDTO> rows = client.search(new TraceSearchRequest(),
                List.of(new TraceScope("business", "shared", "alloc-movie")));

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.getRootService()).isEqualTo("movie");
            assertThat(row.getRootName()).isEqualTo("GET /movies");
            assertThat(row.getDurationMs()).isEqualTo(15);
            assertThat(row.getSpanCount()).isEqualTo(1);
            assertThat(row.getServiceCount()).isNull();
        });
        server.verify();
    }

    @Test
    void tenantSummarySupportsAttributeOnlyNamesAndNeverFallsBackToTheTraceRoot() {
        server.expect(request -> { })
                .andRespond(withSuccess("""
                        {"traces":[
                          {"traceID":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","spanSet":{"spans":[{"attributes":[
                            {"key":"resource.service.name","value":{"stringValue":"worker"}},
                            {"key":"name","value":{"stringValue":"process"}}
                          ]}]}},
                          {"traceID":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                           "rootServiceName":"private-root","rootTraceName":"GET /private",
                           "spanSet":{"spans":[{"startTimeUnixNano":"1000000000"}]}}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        List<TraceSummaryDTO> rows = client.search(new TraceSearchRequest(),
                List.of(new TraceScope("business", "shared", "alloc-movie")));

        assertThat(rows).extracting(TraceSummaryDTO::getRootService).containsExactly("worker", null);
        assertThat(rows).extracting(TraceSummaryDTO::getRootName).containsExactly("process", null);
        server.verify();
    }

    @Test
    void aLargeTenantScopeIsSplitIntoSeveralTempoQueriesAndMerged() {
        // 12 个长命名空间 → 单条 query 超预算 → 切批。两批结果按 traceID 去重、按开始时间倒序
        String suffix = "x".repeat(24);
        List<TraceScope> scopes = IntStream.range(0, 12)
                .mapToObj(i -> new TraceScope("coding-cluster", String.format("ns-%02d-%s", i, suffix), "a" + i))
                .toList();

        server.expect(request -> {
                    String query = URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            StandardCharsets.UTF_8);
                    assertThat(query).contains("ns-00-").doesNotContain("ns-11-");
                })
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"100"}]}},
                        {"traceID":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"200"}]}}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(request -> {
                    String query = URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            StandardCharsets.UTF_8);
                    assertThat(query).contains("ns-11-");
                })
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"200"}]}},
                        {"traceID":"cccccccccccccccccccccccccccccccc","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"300"}]}}]}
                        """, MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setStart(1000L);
        req.setEnd(2000L);
        List<TraceSummaryDTO> out = client.search(req, scopes);
        assertThat(out).allMatch(row -> row.getRootService() == null);

        assertThat(out).extracting(TraceSummaryDTO::getTraceId).containsExactly(
                "cccccccccccccccccccccccccccccccc",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        server.verify();
    }

    @Test
    void serviceOptionsAreAlsoScopedToTheTenantNamespaces() {
        server.expect(request -> {
                    String query = URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            StandardCharsets.UTF_8);
                    assertThat(query).contains("resource.k8s.namespace.name = \"movie-ns\"");
                })
                .andRespond(withSuccess("""
                        {"tagValues":[{"type":"string","value":"movie"}]}
                        """, MediaType.APPLICATION_JSON));

        List<String> services = client.serviceNames("coding-cluster", 1000L, 2000L,
                List.of(new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns")));

        assertThat(services).containsExactly("movie");
        server.verify();
    }

    @Test
    void emptyTenantTagsUseOnlyMatchingSpansInTheSameScopeAndTimeRange() {
        server.expect(request -> assertThat(request.getURI().getPath())
                        .isEqualTo("/api/v2/search/tag/resource.service.name/values"))
                .andRespond(withSuccess("{\"tagValues\":[]}", MediaType.APPLICATION_JSON));
        server.expect(request -> {
                    assertThat(request.getURI().getPath()).isEqualTo("/api/search");
                    assertThat(request.getURI().getQuery())
                            .contains("resource.cluster.name = \"business\"")
                            .contains("resource.k8s.namespace.name = \"shared\"")
                            .contains("resource.platform.allocation.id = \"alloc-movie\"")
                            .contains("| select(resource.service.name)", "start=1000", "end=2000", "limit=200");
                })
                .andRespond(withSuccess("""
                        {"traces":[
                          {"rootServiceName":"private-root","serviceStats":{"private-root":{"spanCount":1}},
                           "spanSets":[{"spans":[
                             {"attributes":[{"key":"service.name","value":{"stringValue":"worker"}}]},
                             {"attributes":[{"key":"service.name","value":{"stringValue":"movie"}}]}
                           ]}]},
                          {"spanSet":{"spans":[{"attributes":[
                            {"key":"resource.service.name","value":{"stringValue":"movie"}}
                          ]}]}},
                          {"rootServiceName":"private-root","spanSet":{"spans":[{}]}}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        List<String> services = client.serviceNames("business", "shared", 1000L, 2000L,
                List.of(new TraceScope("business", "shared", "alloc-movie")));

        assertThat(services).containsExactly("movie", "worker");
        server.verify();
    }

    @Test
    void aTempo400RetainsOnlyTheTraceQlErrorPosition() {
        // 保留语法错误位置，避免展示错误体中的查询原文。
        server.expect(request -> { })
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.TEXT_PLAIN)
                .body("parse error at line 1, col 2049: syntax error: unexpected $end private-traceql"));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setStart(1000L);
        req.setEnd(2000L);

        assertThatThrownBy(() -> client.search(req))
                .hasMessageContaining("HTTP 400")
                .hasMessageContaining("line 1, col 2049").hasMessageNotContaining("private-traceql");
    }

    @Test
    void theNamespaceFilterBecomesAResourceCondition() {
        server.expect(request -> {
                    String query = URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            StandardCharsets.UTF_8);
                    assertThat(query).contains("resource.k8s.namespace.name = \"movie-ns\"");
                })
                .andRespond(withSuccess("{\"traces\":[]}", MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setNamespace("movie-ns");
        req.setStart(1000L);
        req.setEnd(2000L);
        client.search(req);

        server.verify();
    }

    @Test
    void anInvalidTraceIdIsRejected() {
        assertThatThrownBy(() -> client.get("../../etc/passwd"))
                .hasMessageContaining("traceId");
    }

    @Test
    void queryFailureDoesNotEchoRequestOrTraceContent() {
        server.expect(request -> { }).andRespond(withException(new IOException("private-tempo")));
        assertThatThrownBy(() -> client.search(new TraceSearchRequest()))
                .hasMessageContaining("Tempo").hasMessageNotContaining("private-tempo")
                .hasMessageNotContaining("http://");
        server.verify();
    }
}
