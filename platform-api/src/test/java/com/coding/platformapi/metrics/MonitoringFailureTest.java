package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 在本地模拟上游查询、解析和传输失败，验证错误响应与日志均不回显查询内容。 */
@ExtendWith(OutputCaptureExtension.class)
class MonitoringFailureTest {
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/private-backend";
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"transport", "malformed", "rejected"})
    void prometheus(String mode, CapturedOutput output) {
        respond(mode);
        PromDiscoveryClient client = new PromDiscoveryClient();
        assertThatThrownBy(() -> client.scrapePools(baseUrl))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("Prometheus")
                .hasMessageNotContaining("private-");
        assertThat(output.getAll()).doesNotContain("private-");
    }

    @ParameterizedTest
    @ValueSource(strings = {"transport", "malformed", "rejected"})
    void thanos(String mode, CapturedOutput output) {
        respond(mode);
        TenantMetricScope scope = mock(TenantMetricScope.class);
        when(scope.restrict("query")).thenReturn("private-query");
        ThanosQueryClient client = new ThanosQueryClient(baseUrl, scope);
        assertThatThrownBy(() -> client.query("query", null, Object.class))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("Thanos")
                .hasMessageNotContaining("private-");
        assertThat(output.getAll()).doesNotContain("private-");
    }

    private void respond(String mode) {
        if ("transport".equals(mode)) {
            server.stop(0);
            return;
        }
        String body = "malformed".equals(mode) ? "private-invalid-json"
                : "{\"status\":\"error\",\"error\":\"private-response\",\"errorType\":\"private-kind\"}";
        server.createContext("/", exchange -> {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
    }
}
