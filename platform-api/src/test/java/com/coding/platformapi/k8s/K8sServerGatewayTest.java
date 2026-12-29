package com.coding.platformapi.k8s;

import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.audit.AuditHeaders;
import com.coding.data.models.system.PlatformAuditLog;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 后台任务（虚拟线程）调用 k8s-server 的凭据传递。
 *
 * <p>真实故障：组件安装在虚拟线程里执行，那里没有请求上下文 → 不带 Authorization →
 * k8s-server 401 → 操作记录 FAILED。修法是让调用方把 Authorization 显式带进 worker。
 */
class K8sServerGatewayTest {

    private HttpServer server;
    private K8sServerGateway gateway;
    private final AtomicReference<String> received = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ping", exchange -> {
            received.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            byte[] body = "{\"code\":200,\"msg\":\"ok\",\"data\":null}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        gateway = new K8sServerGateway("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** 未收到中间件写入回执时必须明确区分结果未知与业务拒绝。 */
    @Test
    void missingMiddlewareResponseCannotConfirmRejection() {
        respondOn("/middleware/redis/instances", 502, "");
        K8sMiddlewareClient client = new K8sMiddlewareClient(gateway);
        assertThatThrownBy(() -> client.create("redis", null))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("无法确认");
    }

    private void ping() {
        gateway.exchange(HttpMethod.GET, "/ping", null, null, gateway.responseType(Object.class));
    }

    private void respondOn(String path, int status, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    @Test
    void streamingResponseCarriesVerifiedTargetAndExecutionIdentity() {
        server.createContext("/download", exchange -> {
            received.set(exchange.getRequestHeaders().getFirst(AuditHeaders.REQUEST));
            exchange.getResponseHeaders().set(AuditHeaders.TARGET, "tenant/cluster/demo");
            exchange.getResponseHeaders().set(AuditHeaders.IDENTITY, "SA:tn-demo");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        try (AuditTrail ignored = AuditTrail.open(null, null)) {
            gateway.streamGet("/download", null, OutputStream.nullOutputStream());
            PlatformAuditLog row = new PlatformAuditLog();
            AuditTrail.apply(row);
            assertThat(row.getExecutionIdentity()).isEqualTo("SA:tn-demo");
            assertThat(row.getTenantId()).isEqualTo("tenant");
            assertThat(row.getNamespace()).isEqualTo("demo");
            assertThat(row.getRequestId()).isNotBlank().isEqualTo(received.get());
        }
    }

    private void call(String path) {
        gateway.exchange(HttpMethod.GET, path, null, null, gateway.responseType(Object.class));
    }

    /** k8s-server 的 401 信封里 code 是 4003 不是 401，只有 HTTP 状态码可靠。 */
    @Test
    void http401WithJsonBodyIsUnauthorized() {
        respondOn("/json401", 401, "{\"code\":4003,\"msg\":\"未登录\",\"data\":null}");

        assertThatThrownBy(() -> call("/json401"))
                .isInstanceOf(K8sServerUnauthorizedException.class)
                .hasMessage("未登录");
    }

    @Test
    void http401WithEmptyBodyIsUnauthorized() {
        respondOn("/empty401", 401, "");

        assertThatThrownBy(() -> call("/empty401")).isInstanceOf(K8sServerUnauthorizedException.class);
    }

    @Test
    void istioHttpsRequestDoesNotReturnUpstreamCredentialDetails() {
        respondOn("/components/istio-https", 200, """
                {"code":4004,"msg":"invalid key: example-private-key","data":null}
                """);

        assertThatThrownBy(() -> call("/components/istio-https"))
                .hasMessageContaining("Istio HTTPS").hasMessageNotContaining("example-private-key");
    }

    @Test
    void istioHttpsMalformedResponsesDoNotExposeResponsePreviews() {
        respondOn("/components/istio-https", 502, "example-private-key");

        assertThatThrownBy(() -> call("/components/istio-https"))
                .hasMessageContaining("响应解析失败").hasMessageNotContaining("example-private-key");
    }

    /** 执行面返回的集群配置错误必须保留原始业务码，不能触发重新认证。 */
    @Test
    void missingKubeconfigKeepsItsBusinessCode() {
        respondOn("/kube", 200, "{\"code\":10055,\"msg\":\"kube config 不存在\",\"data\":null}");
        assertThatThrownBy(() -> call("/kube"))
                .isNotInstanceOf(K8sServerUnauthorizedException.class)
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(10055));
    }

    /** 旧执行面可能返回 4004，仍按 HTTP 状态判断是否为认证失败。 */
    @Test
    void otherErrorsAreNotUnauthorized() {
        respondOn("/kube", 200, "{\"code\":4004,\"msg\":\"kube config 不存在\",\"data\":null}");
        respondOn("/empty500", 500, "");

        assertThatThrownBy(() -> call("/kube"))
                .isInstanceOf(CloudPlatformException.class)
                .isNotInstanceOf(K8sServerUnauthorizedException.class);
        assertThatThrownBy(() -> call("/empty500"))
                .isInstanceOf(CloudPlatformException.class)
                .isNotInstanceOf(K8sServerUnauthorizedException.class);
    }

    @Test
    void aDelegatedAuthorizationIsUsedWhenThereIsNoRequestContext() {
        K8sServerGateway.runAs("Bearer test-token", this::ping);

        assertThat(received.get()).isEqualTo("Bearer test-token");
    }

    @Test
    void withoutDelegationNoAuthorizationHeaderIsSent() {
        ping();

        assertThat(received.get()).isNull();
    }

    @Test
    void theDelegationDoesNotLeakPastItsScope() {
        K8sServerGateway.runAs("Bearer test-token", () -> { });

        assertThat(K8sServerGateway.delegatedAuthorization()).isNull();
    }

    @Test
    void theDelegationIsClearedEvenWhenTheBodyThrows() {
        assertThatThrownBy(() -> K8sServerGateway.runAs("Bearer test-token", () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(K8sServerGateway.delegatedAuthorization()).isNull();
    }
}
