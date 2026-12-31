package com.coding.platformapi.metrics;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过本地 HTTP 响应验证标签集合与采集目标的筛选规则。 */
class PromDiscoveryClientTest {
    private final PromDiscoveryClient client = new PromDiscoveryClient();

    private HttpServer respond(String json) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/targets", exchange -> {
            try (exchange) {
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders("scrapePool=pool".equals(exchange.getRequestURI().getQuery()) ? 200 : 400,
                        body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        return server;
    }

    @Test
    void separatesLabelsAndDeduplicatesTargetsByJobAndInstance() throws IOException {
        HttpServer server = respond("""
                {"status":"success","data":{"activeTargets":[
                 {"discoveredLabels":{"node":"a"}},
                 {"labels":{"job":"a","instance":"host"}},
                 {"labels":{"job":"a","instance":"host","app":"web"}},
                 {"labels":{"job":"b","instance":"host"}},
                 {"labels":{"job":"c","instance":" "}}]}}
                """);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PromDiscoveryClient.TargetLabelSets labels = client.labelSets(base, "pool");
            assertThat(labels.discovered()).containsExactly("node");
            assertThat(labels.relabeled()).containsExactlyInAnyOrder("job", "instance", "app");
            assertThat(client.targetRefs(base, "pool")).containsExactly(
                    new PromDiscoveryClient.TargetRef("a", "host"), new PromDiscoveryClient.TargetRef("b", "host"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void absentDataHasNoLabelsOrTargets() throws IOException {
        HttpServer server = respond("{\"status\":\"success\"}");
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThat(client.labelSets(base, "pool").discovered()).isEmpty();
            assertThat(client.labelSets(base, "pool").relabeled()).isEmpty();
            assertThat(client.targetRefs(base, "pool")).isEmpty();
        } finally {
            server.stop(0);
        }
    }
}
