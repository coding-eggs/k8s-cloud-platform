package com.coding.platformapi.trace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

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

        var out = client.search(req);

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

        var out = client.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");

        assertThat(out.getSpans()).hasSize(1);
        var span = out.getSpans().get(0);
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

        var out = client.get("dddddddddddddddddddddddddddddddd");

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

        var out = client.serviceNames("coding-cluster", 1000L, 2000L);

        assertThat(out).containsExactly("movie", "order");
        server.verify();
    }

    @Test
    void searchAddsErrorAndDurationFiltersToTraceQl() {
        server.expect(request -> {
                    String query = java.net.URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            java.nio.charset.StandardCharsets.UTF_8);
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

        var out = client.search(req);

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
                    String query = java.net.URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            java.nio.charset.StandardCharsets.UTF_8);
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
        client.search(req, java.util.List.of(
                new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns"),
                new TraceScope("coding-cluster", "shared", "alloc-shared"),
                new TraceScope("other-cluster", "solo", "alloc-solo")));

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

        var rows = client.search(new TraceSearchRequest(),
                java.util.List.of(new TraceScope("business", "shared", "alloc-movie")));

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

        var rows = client.search(new TraceSearchRequest(),
                java.util.List.of(new TraceScope("business", "shared", "alloc-movie")));

        assertThat(rows).extracting(TraceSummaryDTO::getRootService).containsExactly("worker", null);
        assertThat(rows).extracting(TraceSummaryDTO::getRootName).containsExactly("process", null);
        server.verify();
    }

    @Test
    void aLargeTenantScopeIsSplitIntoSeveralTempoQueriesAndMerged() {
        // 12 个长命名空间 → 单条 query 超预算 → 切批。两批结果按 traceID 去重、按开始时间倒序
        String suffix = "x".repeat(24);
        java.util.List<TraceScope> scopes = java.util.stream.IntStream.range(0, 12)
                .mapToObj(i -> new TraceScope("coding-cluster", String.format("ns-%02d-%s", i, suffix), "a" + i))
                .toList();

        server.expect(request -> {
                    String query = java.net.URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            java.nio.charset.StandardCharsets.UTF_8);
                    assertThat(query).contains("ns-00-").doesNotContain("ns-11-");
                })
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"100"}]}},
                        {"traceID":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"200"}]}}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(request -> {
                    String query = java.net.URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            java.nio.charset.StandardCharsets.UTF_8);
                    assertThat(query).contains("ns-11-");
                })
                .andRespond(withSuccess("""
                        {"traces":[{"traceID":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"200"}]}},
                        {"traceID":"cccccccccccccccccccccccccccccccc","rootServiceName":"hidden","spanSet":{"spans":[{"startTimeUnixNano":"300"}]}}]}
                        """, MediaType.APPLICATION_JSON));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setStart(1000L);
        req.setEnd(2000L);
        var out = client.search(req, scopes);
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
                    String query = java.net.URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            java.nio.charset.StandardCharsets.UTF_8);
                    assertThat(query).contains("resource.k8s.namespace.name = \"movie-ns\"");
                })
                .andRespond(withSuccess("""
                        {"tagValues":[{"type":"string","value":"movie"}]}
                        """, MediaType.APPLICATION_JSON));

        var services = client.serviceNames("coding-cluster", 1000L, 2000L,
                java.util.List.of(new TraceScope("coding-cluster", "movie-ns", "alloc-movie-ns")));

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

        var services = client.serviceNames("business", "shared", 1000L, 2000L,
                java.util.List.of(new TraceScope("business", "shared", "alloc-movie")));

        assertThat(services).containsExactly("movie", "worker");
        server.verify();
    }

    @Test
    void aTempo400CarriesItsResponseBodyInTheMessage() {
        // 只报「HTTP 400」等于把排障线索扔掉：Tempo 的正文才是 TraceQL 出错位置
        server.expect(request -> { })
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.TEXT_PLAIN)
                        .body("parse error at line 1, col 2049: syntax error: unexpected $end"));

        TraceSearchRequest req = new TraceSearchRequest();
        req.setStart(1000L);
        req.setEnd(2000L);

        assertThatThrownBy(() -> client.search(req))
                .hasMessageContaining("HTTP 400")
                .hasMessageContaining("unexpected $end");
    }

    @Test
    void theNamespaceFilterBecomesAResourceCondition() {
        server.expect(request -> {
                    String query = java.net.URLDecoder.decode(
                            String.valueOf(request.getURI().getRawQuery()),
                            java.nio.charset.StandardCharsets.UTF_8);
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
}
