package com.coding.platformapi.components;

import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.platformapi.components.PodExecHandshakeInterceptor.Target;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 控制上游建连和首帧的先后关系，验证握手未完成、正常退出和中途关闭。 */
class PodExecRelayLifecycleTest {
    private static final TextMessage READY = new TextMessage("{\"type\":\"ready\"}");
    private static final TextMessage RESIZE = new TextMessage("{\"type\":\"resize\",\"cols\":108,\"rows\":32}");
    private static final TextMessage INPUT = new TextMessage("{\"type\":\"input\",\"data\":\"hello\"}");
    private final PodExecHandshakeInterceptor authorization = mock();
    private final PodExecRelayHandler relay = new PodExecRelayHandler(JsonMapper.builder().build(), authorization);
    private final StandardWebSocketClient client = mock();
    private final WebSocketSession browser = mock();
    private final WebSocketSession upstream = mock();
    private final CompletableFuture<WebSocketSession> opening = new CompletableFuture<>();
    private WebSocketHandler listener;

    @BeforeEach
    void startBrowserHandshake() {
        ReflectionTestUtils.setField(relay, "wsClient", client);
        ReflectionTestUtils.setField(relay, "k8sServerUrl", "http://localhost");
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("terminalTarget", new Target(PodTerminalRoute.TENANT, "user", "t", "c", "ns", "pod",
                "app", "exec", Instant.now().plusSeconds(60), "allocation", "uid"));
        attributes.put("terminalBearer", "fixture");
        when(browser.getAttributes()).thenReturn(attributes);
        when(browser.getId()).thenReturn("b");
        when(browser.isOpen()).thenReturn(true);
        when(browser.getHandshakeHeaders()).thenReturn(new HttpHeaders());
        when(browser.getUri()).thenReturn(URI.create("ws://localhost/api/ws/pod/exec?clusterId=c"));
        when(upstream.isOpen()).thenReturn(true);
        ArgumentCaptor<WebSocketHandler> capture = ArgumentCaptor.forClass(WebSocketHandler.class);
        when(client.execute(capture.capture(), any(WebSocketHttpHeaders.class), any(URI.class))).thenReturn(opening);
        relay.afterConnectionEstablished(browser);
        listener = capture.getValue();
    }

    @Test
    void readyCanArriveBeforeConnectFutureCompletes() throws Exception {
        listener.afterConnectionEstablished(upstream);
        verify(browser, never()).sendMessage(any());
        // 浏览器在看到执行面 ready 后立即发送尺寸和输入，此时 execute 的 Future 可能尚未完成。
        listener.handleMessage(upstream, READY);
        verify(browser).sendMessage(READY);
        relay.handleMessage(browser, RESIZE);
        relay.handleMessage(browser, INPUT);
        InOrder order = inOrder(upstream);
        order.verify(upstream).sendMessage(RESIZE);
        order.verify(upstream).sendMessage(INPUT);
        opening.complete(upstream);
        verify(upstream).sendMessage(INPUT);
    }

    @Test
    void earlyFramesStayInOrderOnTheSameConnectionAndPingIsLocal() throws Exception {
        relay.handleMessage(browser, RESIZE);
        relay.handleMessage(browser, new TextMessage("{\"type\":\"ping\"}"));
        relay.handleMessage(browser, INPUT);
        verify(browser).sendMessage(new TextMessage("{\"type\":\"pong\"}"));
        listener.afterConnectionEstablished(upstream);
        opening.complete(upstream);
        // 上游 WebSocket 握手成功时，容器的执行连接和输入流仍可能没有建立。
        verify(upstream, never()).sendMessage(any());
        listener.handleMessage(upstream, READY);
        InOrder order = inOrder(upstream);
        order.verify(upstream).sendMessage(RESIZE);
        order.verify(upstream).sendMessage(INPUT);
        order.verifyNoMoreInteractions();
    }

    @Test
    void inputBetweenTransportOpenAndReadyWaitsAndIsNeverReplayedTwice() throws Exception {
        listener.afterConnectionEstablished(upstream);
        opening.complete(upstream);
        relay.handleMessage(browser, INPUT);
        listener.handleMessage(upstream, new TextMessage("{\"type\":\"output\",\"data\":\"welcome\"}"));
        verify(upstream, never()).sendMessage(any());
        listener.handleMessage(upstream, READY);
        listener.handleMessage(upstream, READY);
        verify(upstream).sendMessage(INPUT);
        verify(browser).sendMessage(READY);
    }

    @Test
    void pendingFrameOverflowClosesInsteadOfExecutingOnlyPartOfTheInput() throws Exception {
        for (int i = 0; i < 17; i++) {
            relay.handleMessage(browser, INPUT);
        }
        verify(browser).close(CloseStatus.SERVER_ERROR);
        listener.afterConnectionEstablished(upstream);
        listener.handleMessage(upstream, READY);
        verify(upstream, never()).sendMessage(any());
    }

    @Test
    void pendingCharacterLimitAlsoAppliesToASmallNumberOfLargeMessages() throws Exception {
        TextMessage part = new TextMessage("a".repeat(6000));
        relay.handleMessage(browser, part);
        relay.handleMessage(browser, part);
        relay.handleMessage(browser, part);
        verify(browser).close(CloseStatus.SERVER_ERROR);
        verify(upstream, never()).sendMessage(any());
    }

    @Test
    void forwardingFailureWhileDrainingCannotAnnounceReady() throws Exception {
        relay.handleMessage(browser, INPUT);
        listener.afterConnectionEstablished(upstream);
        doThrow(new IOException("offline")).when(upstream).sendMessage(INPUT);
        listener.handleMessage(upstream, READY);
        verify(browser, never()).sendMessage(READY);
        verify(browser).close(CloseStatus.SERVER_ERROR);
        verify(upstream).close(CloseStatus.SERVER_ERROR);
    }

    @Test
    void browserClosingDuringHandshakeCancelsPendingInputAndLateUpstream() throws Exception {
        relay.handleMessage(browser, INPUT);
        when(browser.isOpen()).thenReturn(false);
        relay.afterConnectionClosed(browser, CloseStatus.GOING_AWAY);
        listener.afterConnectionEstablished(upstream);
        opening.complete(upstream);
        verify(upstream).close(CloseStatus.GOING_AWAY);
        verify(upstream, never()).sendMessage(any());
        verify(browser, never()).sendMessage(any());
    }

    @Test
    void permissionRevokedDuringHandshakePreventsQueuedInputFromBeingForwarded() throws Exception {
        relay.handleMessage(browser, INPUT);
        // 权限复查失败后即使浏览器的关闭回调尚未到达，也不能把输入发给迟到的上游。
        relay.recheckTerminals();
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
        listener.afterConnectionEstablished(upstream);
        opening.complete(upstream);
        verify(upstream).close(any(CloseStatus.class));
        verify(upstream, never()).sendMessage(any());
    }

    @Test
    void exitIsForwardedBeforeNormalCloseWithoutLateRegistration() throws Exception {
        listener.afterConnectionEstablished(upstream);
        TextMessage exit = new TextMessage("{\"type\":\"exit\",\"code\":7,\"bytes\":0}");
        listener.handleMessage(upstream, exit);
        listener.afterConnectionClosed(upstream, CloseStatus.NORMAL);
        opening.complete(upstream);
        InOrder order = inOrder(browser);
        order.verify(browser).sendMessage(exit);
        order.verify(browser).close(CloseStatus.NORMAL);
        relay.handleMessage(browser, INPUT);
        verify(upstream, never()).sendMessage(any());
    }

    @Test
    void upstreamCloseCannotExposeDiagnosticsInTheBrowserCloseFrame() throws Exception {
        listener.afterConnectionEstablished(upstream);
        when(upstream.isOpen()).thenReturn(false);
        listener.afterConnectionClosed(upstream, CloseStatus.POLICY_VIOLATION.withReason("private diagnostic"));
        verify(browser).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    void abnormalCloseDoesNotForwardTheLocalOnlyCloseCode() throws Exception {
        listener.afterConnectionEstablished(upstream);
        when(upstream.isOpen()).thenReturn(false);
        listener.afterConnectionClosed(upstream, CloseStatus.NO_CLOSE_FRAME);
        verify(browser).close(CloseStatus.SERVER_ERROR);
    }

    @Test
    void upstreamCloseFailureStillReleasesTheBrowser() throws Exception {
        listener.afterConnectionEstablished(upstream);
        doThrow(new IllegalStateException("already closed")).when(upstream).close(CloseStatus.SERVER_ERROR);
        listener.handleTransportError(upstream, new IOException("broken"));
        verify(browser).close(CloseStatus.SERVER_ERROR);
        relay.shutdown();
        verify(upstream).close(CloseStatus.SERVER_ERROR);
    }

    @Test
    void startupFailureNeverForwardsTheRawCause() throws Exception {
        opening.completeExceptionally(new IOException("private diagnostic"));
        ArgumentCaptor<TextMessage> frame = ArgumentCaptor.forClass(TextMessage.class);
        verify(browser).sendMessage(frame.capture());
        assertThat(frame.getValue().getPayload()).contains("error").doesNotContain("private diagnostic");
        verify(browser).close(CloseStatus.SERVER_ERROR);
    }
}
