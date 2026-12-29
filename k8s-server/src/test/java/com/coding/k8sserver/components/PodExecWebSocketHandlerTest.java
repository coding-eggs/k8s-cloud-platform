package com.coding.k8sserver.components;

import com.coding.common.audit.AuditAction;
import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformAuditLogMapper;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 从握手后的真实入口验证身份选择、执行流、审计与退出顺序，不连接集群。 */
class PodExecWebSocketHandlerTest {
    private static final String QUERY = "clusterId=c&namespace=ns&name=pod&container=app";
    private final KubernetesClientFactory clients = mock();
    private final ResourceAccessResolver access = mock();
    private final PlatformAuditLogMapper audits = mock();
    private final JsonMapper json = JsonMapper.builder().build();
    private final PodExecWebSocketHandler handler = new PodExecWebSocketHandler(clients, access, json, audits);
    private final WebSocketSession socket = mock();
    private final Authentication auth = mock();
    private final KubernetesClient client = mock();
    private final ContainerResource container = mock(ContainerResource.class, RETURNS_SELF);
    private final ExecWatch watch = mock();
    private final CompletableFuture<Integer> exit = new CompletableFuture<>();
    private final List<JsonNode> frames = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private final Map<String, Object> attributes = new HashMap<>();

    @BeforeEach
    void prepare() throws IOException {
        attributes.put(PodExecWebSocketHandler.ATTR_AUTH, auth);
        attributes.put("terminalRoute", PodTerminalRoute.TENANT);
        when(auth.getName()).thenReturn("user");
        when(socket.getAttributes()).thenReturn(attributes);
        when(socket.getId()).thenReturn("terminal");
        when(socket.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(socket.isOpen()).thenReturn(true);
        // 保留每一帧和关闭事件的实际顺序，模拟浏览器接收到的消息。
        doAnswer(invocation -> {
            TextMessage message = invocation.getArgument(0);
            JsonNode frame = json.readTree(message.getPayload());
            frames.add(frame);
            events.add(frame.path("type").asString());
            return null;
        }).when(socket).sendMessage(any());
        doAnswer(invocation -> {
            CloseStatus status = invocation.getArgument(0);
            events.add("close:" + status.getCode());
            return null;
        }).when(socket).close(any(CloseStatus.class));

        // 请求未指定租户时，凭据只能使用边界校验返回的租户。
        when(access.requireTenantScope(auth, null, "c", "ns")).thenReturn("checked");
        when(clients.getTenantClient("c", "checked")).thenReturn(client);
        when(clients.getAdminClient("c")).thenReturn(client);
        MixedOperation<Pod, PodList, PodResource> pods = mock();
        NonNamespaceOperation<Pod, PodList, PodResource> namespaced = mock();
        PodResource pod = mock();
        when(client.pods()).thenReturn(pods);
        when(pods.inNamespace("ns")).thenReturn(namespaced);
        when(namespaced.withName("pod")).thenReturn(pod);
        when(pod.inContainer("app")).thenReturn(container);
        when(container.exec(any(String[].class))).thenReturn(watch);
        when(watch.exitCode()).thenReturn(exit);
    }

    private void connect(String query) {
        when(socket.getUri()).thenReturn(URI.create("ws://localhost" + PodTerminalRoute.TENANT.path() + "?" + query));
        handler.afterConnectionEstablished(socket);
    }

    private PlatformAuditLog audit() {
        ArgumentCaptor<PlatformAuditLog> row = ArgumentCaptor.forClass(PlatformAuditLog.class);
        verify(audits).insert(row.capture());
        return row.getValue();
    }

    private OutputStream output() {
        ArgumentCaptor<OutputStream> sink = ArgumentCaptor.forClass(OutputStream.class);
        verify(container).writingOutput(sink.capture());
        return sink.getValue();
    }

    @Test
    void terminalIsReadyOnlyAfterInitialResizeAndExitRegistration() throws Exception {
        connect(QUERY + "&cols=bad&rows=30");
        InOrder order = inOrder(access, clients, watch, socket);
        order.verify(access).requireTenantScope(auth, null, "c", "ns");
        order.verify(clients).getTenantClient("c", "checked");
        verify(clients, never()).getAdminClient(anyString());
        order.verify(watch).resize(80, 30);
        order.verify(watch).exitCode();
        order.verify(socket).sendMessage(any(TextMessage.class));
        assertThat(events).containsExactly("ready");
        verify(container).withTTY();
        OutputStream stdout = output();
        verify(container).writingError(stdout);

        handler.handleTextMessage(socket, new TextMessage("{\"type\":\"resize\",\"cols\":100,\"rows\":40}"));
        verify(watch).resize(100, 40);
        handler.handleTextMessage(socket, new TextMessage("{\"type\":\"input\",\"data\":\"测试\"}"));
        ArgumentCaptor<InputStream> input = ArgumentCaptor.forClass(InputStream.class);
        verify(container).readingInput(input.capture());
        assertThat(input.getValue().readNBytes(6)).isEqualTo("测试".getBytes(StandardCharsets.UTF_8));
        PlatformAuditLog row = audit();
        assertThat(row.getAction()).isEqualTo(AuditAction.TERMINAL_CONNECT);
        assertThat(row.getTenantId()).isEqualTo("checked");
        assertThat(row.getResult()).isEqualTo("SUCCESS");
    }

    @Test
    void clusterRouteChecksBothAdminAndNamespaceBeforeUsingAdminClient() {
        attributes.put("terminalRoute", PodTerminalRoute.CLUSTER);
        connect(QUERY + "&tenantId=t");
        InOrder order = inOrder(access, clients);
        order.verify(access).assertClusterAdmin(auth, "c");
        order.verify(access).resolveNamespacedAccess(auth, "t", "c", "ns");
        order.verify(clients).getAdminClient("c");
        verify(clients, never()).getTenantClient(anyString(), anyString());
        handler.closeExpiredSessions();
        verify(access, never()).mayAccessNamespace(any(), any(), any());
        assertThat(audit().getResult()).isEqualTo("SUCCESS");
    }

    @Test
    void deniedTenantCannotOpenOrRevealUpstreamDetails() {
        when(access.requireTenantScope(auth, "other", "c", "ns")).thenThrow(
                new CloudPlatformException(EnumResponseType.TENANT_MISMATCH, "private diagnostic"));
        connect(QUERY + "&tenantId=other&download=/example");
        assertThat(events).containsExactly("error", "close:1008");
        assertThat(frames.getFirst().path("message").asString()).isEqualTo(EnumResponseType.TENANT_MISMATCH.getMsg());
        verifyNoInteractions(clients);
        PlatformAuditLog row = audit();
        assertThat(row.getResult()).isEqualTo("DENIED");
        assertThat(row.getAction()).isEqualTo(AuditAction.TERMINAL_DOWNLOAD);
    }

    /** 客户端初始化时缺少集群配置，终端应显示对应的预定义提示，避免误报会话过期或暴露底层细节。 */
    @Test
    void missingKubeconfigShowsTheClusterErrorAndClosesTheTerminal() {
        when(clients.getTenantClient("c", "checked")).thenThrow(
                new CloudPlatformException(EnumResponseType.NON_KUBE_CONFIG, "private diagnostic"));

        connect(QUERY);

        assertThat(events).containsExactly("error", "close:1008");
        assertThat(frames.getFirst().path("message").asString()).isEqualTo("kube config 不存在");
        assertThat(audit().getResult()).isEqualTo("DENIED");
        verifyNoInteractions(container);
    }

    @Test
    void missingRouteCannotBeSelectedViaQuery() {
        attributes.remove("terminalRoute");
        connect(QUERY + "&scope=cluster");
        assertThat(events).containsExactly("error", "close:1008");
        assertThat(audit().getResult()).isEqualTo("DENIED");
        verifyNoInteractions(access, clients);
    }

    @Test
    void missingRequiredParameterStopsBeforeAccessCheck() {
        connect("namespace=ns&name=pod");
        assertThat(events).containsExactly("error", "close:1008");
        assertThat(frames.getFirst().path("message").asString()).contains("clusterId");
        verifyNoInteractions(access, clients);
    }

    @Test
    void initialResizeFailureClosesWatchBeforeBrowserCallbackAndCannotSucceedInAudit() {
        doThrow(new IllegalStateException("private diagnostic")).when(watch).resize(80, 24);
        connect(QUERY);
        assertThat(audit().getResult()).isEqualTo("FAILED");
        assertThat(events).containsExactly("error", "close:1011");
        verify(watch).close();
        handler.afterConnectionClosed(socket, CloseStatus.SERVER_ERROR);
        verify(watch).close();
    }

    @Test
    void exitRegistrationFailureDoesNotLeaveAPartiallyOpenedTerminal() {
        when(watch.exitCode()).thenThrow(new IllegalStateException("private diagnostic"));
        connect(QUERY);
        assertThat(audit().getResult()).isEqualTo("FAILED");
        assertThat(events).containsExactly("error", "close:1011");
        verify(watch).close();
        handler.closeExpiredSessions();
        verify(access, never()).mayAccessNamespace(any(), any(), any());
    }

    @Test
    void execFailureReturnsOnlyAStableMessage() {
        when(container.exec(any(String[].class))).thenThrow(new IllegalStateException("private diagnostic"));
        connect(QUERY);
        assertThat(audit().getResult()).isEqualTo("FAILED");
        assertThat(events).containsExactly("error", "close:1011");
        assertThat(frames.getFirst().path("message").asString()).isEqualTo("终端连接建立失败，请稍后重试");
    }

    @Test
    void failedReadyDeliveryReleasesWatchAndDoesNotSendLateExit() throws Exception {
        doThrow(new IOException("closed")).when(socket).sendMessage(any());
        connect(QUERY);
        assertThat(audit().getResult()).isEqualTo("FAILED");
        verify(watch).close();
        exit.complete(0);
        assertThat(events).containsExactly("close:1011");
    }

    @Test
    void splitUtf8SurvivesSingleByteWritesOffsetsAndFullBuffers() throws Exception {
        connect(QUERY);
        OutputStream stdout = output();
        String text = "前缀😀中文€";
        for (byte item : text.getBytes(StandardCharsets.UTF_8)) {
            stdout.write(item);
            stdout.flush();
        }
        String rest = "x".repeat(1023) + "🎯".repeat(600) + "后缀";
        byte[] bytes = ("!" + rest + "!").getBytes(StandardCharsets.UTF_8);
        stdout.write(bytes, 1, bytes.length - 2);
        exit.complete(7);

        String received = frames.stream().filter(frame -> "output".equals(frame.path("type").asString()))
                .map(frame -> frame.path("data").asString()).collect(Collectors.joining());
        assertThat(received).isEqualTo(text + rest);
        assertThat(events).endsWith("exit", "close:1000");
        assertThat(frames.getLast().path("code").asInt()).isEqualTo(7);
        verify(watch).close();
        handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
        verify(watch).close();
    }

    @Test
    void finalPartialUtf8IsReplacedBeforeExitEvenOnAbnormalCompletion() throws Exception {
        connect(QUERY);
        output().write(0xe4);
        assertThat(events).containsExactly("ready");
        exit.completeExceptionally(new IOException("private diagnostic"));
        assertThat(events).containsExactly("ready", "output", "exit", "close:1000");
        assertThat(frames.get(1).path("data").asString()).isEqualTo("\uFFFD");
        assertThat(frames.getLast().path("code").asInt()).isEqualTo(-1);
        verify(watch).close();
    }

    @Test
    void alreadyExitedProcessSendsExitWithoutLateReady() {
        exit.complete(0);
        connect(QUERY);
        assertThat(events).containsExactly("exit", "close:1000");
        assertThat(audit().getResult()).isEqualTo("SUCCESS");
        verify(watch).close();
    }

    @Test
    void closeDuringOpenImmediatelyReleasesTheReturnedWatch() {
        when(container.exec(any(String[].class))).thenAnswer(invocation -> {
            when(socket.isOpen()).thenReturn(false);
            handler.afterConnectionClosed(socket, CloseStatus.GOING_AWAY);
            return watch;
        });
        connect(QUERY);
        verify(watch).close();
        assertThat(events).isEmpty();
        assertThat(audit().getResult()).isEqualTo("FAILED");
    }

    @Test
    void disconnectDuringResizeCannotBeAuditedAsReady() {
        // 首次调整尺寸时浏览器已经断开，后续不能登记退出回调或宣布连接成功。
        doAnswer(invocation -> {
            when(socket.isOpen()).thenReturn(false);
            handler.afterConnectionClosed(socket, CloseStatus.GOING_AWAY);
            return null;
        }).when(watch).resize(80, 24);
        connect(QUERY);
        verify(watch).close();
        verify(watch, never()).exitCode();
        assertThat(events).isEmpty();
        assertThat(audit().getResult()).isEqualTo("FAILED");
    }

    @Test
    void transportFailureReleasesWatchAndClosesTheRemainingSocket() {
        connect(QUERY);
        handler.handleTransportError(socket, new IOException("transport detail"));
        exit.complete(0);
        handler.afterConnectionClosed(socket, CloseStatus.SERVER_ERROR);
        verify(watch).close();
        assertThat(events).containsExactly("ready", "close:1011");
    }

    @Test
    void shutdownClosesTheSocketEvenIfWatchCloseFails() {
        connect(QUERY);
        doThrow(new IllegalStateException("already closed")).when(watch).close();
        handler.shutdown();
        handler.shutdown();
        exit.complete(0);
        verify(watch).close();
        assertThat(events).containsExactly("ready", "close:1001");
    }

    @Test
    void clientDisconnectWinsOverLateExitAndOutput() throws Exception {
        connect(QUERY);
        OutputStream stdout = output();
        handler.afterConnectionClosed(socket, CloseStatus.NORMAL);
        stdout.write('x');
        exit.complete(0);
        handler.shutdown();
        assertThat(events).containsExactly("ready");
        verify(watch).close();
    }

    @Test
    void failedExitDeliveryStillClosesWatchAndSocket() throws Exception {
        connect(QUERY);
        doThrow(new IOException("broken")).when(socket).sendMessage(any());
        exit.complete(0);
        verify(watch).close();
        assertThat(events).containsExactly("ready", "close:1000");
    }

    @Test
    void authorizationRecheckFailureStopsTheWatchWithoutSendingExit() {
        connect(QUERY);
        when(access.mayAccessNamespace("checked", "c", "ns")).thenThrow(new IllegalStateException("offline"));
        handler.closeExpiredSessions();
        exit.complete(0);
        assertThat(events).containsExactly("ready", "close:1008");
        verify(watch).close();
    }

    @Test
    void binaryDownloadPreservesChunkBoundariesAndSendsBytesBeforeClosing() throws Exception {
        connect(QUERY + "&download=%2Fdir%2Fa+b");
        verify(container, never()).readingInput(any());
        verify(container, never()).withTTY();
        verify(watch, never()).resize(anyInt(), anyInt());
        ArgumentCaptor<String[]> command = ArgumentCaptor.forClass(String[].class);
        verify(container).exec(command.capture());
        assertThat(command.getValue()).endsWith("download", "/dir/a b");
        ArgumentCaptor<OutputStream> stderr = ArgumentCaptor.forClass(OutputStream.class);
        verify(container).writingError(stderr.capture());
        stderr.getValue().write("ignored".getBytes(StandardCharsets.UTF_8));
        byte[] data = new byte[3075];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        output().write(data, 1, 3073);
        exit.complete(0);
        assertThat(events).containsExactly("file", "file", "exit", "close:1000");
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        for (JsonNode frame : frames.subList(0, 2)) {
            received.write(Base64.getDecoder().decode(frame.path("data").asString()));
        }
        assertThat(received.toByteArray()).containsExactly(Arrays.copyOfRange(data, 1, 3074));
        assertThat(frames.getLast().path("bytes").asLong()).isEqualTo(3073);
        assertThat(audit().getAction()).isEqualTo(AuditAction.TERMINAL_DOWNLOAD);
        verify(watch).close();
    }

    @Test
    void failedFileFrameCannotMakeTruncatedDataLookComplete() throws Exception {
        connect(QUERY + "&download=/example");
        OutputStream file = output();
        file.write('A');
        // 模拟文件帧发送失败，但进程随后仍报告退出码 0，前端必须能识别缺失的字节。
        doThrow(new IOException("broken")).when(socket).sendMessage(any());
        assertThatThrownBy(() -> file.write('B')).isInstanceOf(IOException.class);
        doAnswer(invocation -> {
            TextMessage message = invocation.getArgument(0);
            frames.add(json.readTree(message.getPayload()));
            return null;
        }).when(socket).sendMessage(any());
        exit.complete(0);
        assertThat(frames.getLast().path("type").asString()).isEqualTo("exit");
        assertThat(frames.getLast().path("bytes").asLong()).isEqualTo(2);
        verify(watch).close();
    }

    @Test
    void invalidDownloadPathDoesNotFallBackToTerminal() {
        connect(QUERY + "&download=relative");
        assertThat(events).containsExactly("error", "close:1011");
        assertThat(frames.getFirst().path("message").asString()).isEqualTo("请输入容器内文件的绝对路径");
        verify(container, never()).exec(any(String[].class));
        assertThat(audit().getResult()).isEqualTo("FAILED");
    }
}
