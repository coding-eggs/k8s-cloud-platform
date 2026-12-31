package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.BytesLimitTerminateTimeTailPrettyLoggable;
import io.fabric8.kubernetes.client.dsl.Loggable;
import io.fabric8.kubernetes.client.dsl.TimeTailPrettyLoggable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证历史容器日志查询参数的转换。 */
class PodLogQueryTest {

    /** 通过本机 HTTP 服务核对 Fabric8 实际发送的实例选择、时间戳和回看行数。 */
    @Test
    void fabric8QueriesTheSelectedContainerInstanceAndStreamsItsBytes() throws Exception {
        List<String> queries = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/namespaces/shop/pods/api/log", exchange -> {
            try (exchange) {
                String query = exchange.getRequestURI().getQuery();
                queries.add(query);
                String body = query.contains("previous=true") ? "previous\n" : "current\n";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        Config config = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (KubernetesClient client = new KubernetesClientBuilder().withConfig(config).build()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (boolean previous : List.of(false, true)) {
                TimeTailPrettyLoggable selected = PodLogQuery.withPrevious(
                        PodLogQuery.open(client, "shop", "api", "web"), previous);
                PodLogQuery.stream(selected, null, 20, null, out);
            }
            assertThat(queries).hasSize(2).allSatisfy(query ->
                    assertThat(query).contains("timestamps=true", "tailLines=20", "container=web"));
            assertThat(queries.getFirst()).doesNotContain("previous=true");
            assertThat(queries.getLast()).contains("previous=true");
            assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("current\nprevious\n");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void previousMapsToTerminatedOnTheFabric8Chain() {
        // ⭐ fabric8 里 previous **不叫** previous()，叫 terminated()。
        //    实测反编译：terminated() → withTerminatedStatus(true) → URL 上的 `&previous=true`。
        //    这一行是整批里唯一一眼看不出对错的地方，所以钉住它。
        BytesLimitTerminateTimeTailPrettyLoggable loggable =
                mock(BytesLimitTerminateTimeTailPrettyLoggable.class);
        TimeTailPrettyLoggable terminated = mock(TimeTailPrettyLoggable.class);
        when(loggable.terminated()).thenReturn(terminated);

        assertThat(PodLogQuery.withPrevious(loggable, true)).isSameAs(terminated);
        verify(loggable).terminated();
    }

    @Test
    void withoutPreviousTheChainIsLeftAlone() {
        // 防"顺手一直带着 previous" —— 那会让所有日志都变成上一代的
        BytesLimitTerminateTimeTailPrettyLoggable loggable =
                mock(BytesLimitTerminateTimeTailPrettyLoggable.class);

        assertThat(PodLogQuery.withPrevious(loggable, false)).isSameAs(loggable);
        verify(loggable, never()).terminated();
    }

    /** 四个查询分支均由查询方释放上游输入流，响应输出流的关闭权留给 Web 容器。 */
    @ParameterizedTest
    @CsvSource({"cursor,20,60", ",20,60", ",,60", ",,"})
    void closesSourceAfterCopy(String since, Integer lines, Integer seconds) throws IOException {
        TimeTailPrettyLoggable query = mock(TimeTailPrettyLoggable.class, RETURNS_DEEP_STUBS);
        InputStream source = spy(new ByteArrayInputStream(new byte[]{42}));
        ByteArrayOutputStream out = spy(new ByteArrayOutputStream());
        when(query.sinceTime("cursor").withPrettyOutput().getLogInputStream()).thenReturn(source);
        when(query.tailingLines(20).withPrettyOutput().getLogInputStream()).thenReturn(source);
        when(query.sinceSeconds(60).withPrettyOutput().getLogInputStream()).thenReturn(source);
        when(query.withPrettyOutput().getLogInputStream()).thenReturn(source);

        PodLogQuery.stream(query, since, lines, seconds, out);

        assertThat(out.toByteArray()).containsExactly(42);
        verify(source).close();
        verify(out, never()).close();
    }

    /** 客户端断开后仍须回收上游，关闭失败不能覆盖原来的写失败。 */
    @Test
    void disconnectKeepsWriteFailureAndClosesSource() throws IOException {
        TimeTailPrettyLoggable query = mock(TimeTailPrettyLoggable.class, RETURNS_DEEP_STUBS);
        InputStream source = spy(new ByteArrayInputStream(new byte[]{42}));
        when(query.withPrettyOutput().getLogInputStream()).thenReturn(source);
        IOException disconnected = new IOException("disconnected");
        IOException closing = new IOException("closing");
        doThrow(closing).when(source).close();
        OutputStream out = new OutputStream() {
            @Override
            public void write(int value) throws IOException {
                throw disconnected;
            }
        };
        assertThatThrownBy(() -> PodLogQuery.stream(query, null, null, null, out))
                .isSameAs(disconnected).hasSuppressedException(closing);
        verify(source).close();
    }

    @Test
    void aHealthyStreamIsJustCopied() throws Exception {
        TimeTailPrettyLoggable loggable = mock(TimeTailPrettyLoggable.class);
        Loggable pretty = mock(Loggable.class);
        when(loggable.withPrettyOutput()).thenReturn(pretty);
        when(pretty.getLogInputStream())
                .thenReturn(new ByteArrayInputStream("hi\n".getBytes(StandardCharsets.UTF_8)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        PodLogQuery.stream(loggable, null, null, null, out);

        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("hi\n");
    }

    /** 上一次实例缺失仍能识别，状态原文、容器名和无 Status 时的连接异常均不能回传。 */
    @ParameterizedTest
    @CsvSource({
            "400, previous terminated container secret-marker in pod demo not found, 上一次",
            "400, container secret-marker is waiting to start, 尚未启动",
            "403, secret-marker, 权限",
            "404, pods secret-marker not found, 不存在",
            "500, https://internal/secret-marker, 日志",
            "0, , 日志"
    })
    void translatesOnlyKnownReasonsAndNeverWritesErrorsIntoLogText(int code, String reason, String hint) {
        TimeTailPrettyLoggable loggable = mock(TimeTailPrettyLoggable.class);
        Loggable pretty = mock(Loggable.class);
        Status status = new Status();
        status.setMessage(reason);
        when(loggable.withPrettyOutput()).thenReturn(pretty);
        when(pretty.getLogInputStream()).thenThrow(new KubernetesClientException(
                "GET https://internal/secret-marker", code, reason == null ? null : status));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        assertThatThrownBy(() -> PodLogQuery.stream(loggable, null, null, null, out))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
                    assertThat(error.getMsg()).contains(hint).doesNotContain("secret-marker", "internal");
                });
        assertThat(out.size()).isZero();
    }
}
