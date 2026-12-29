package com.coding.platformapi.components;

import com.coding.common.audit.AuditHeaders;
import com.coding.common.audit.AuditTrail;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.QueryParameterBearerTokenResolver;
import jakarta.annotation.PreDestroy;
import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.platformapi.components.PodExecHandshakeInterceptor.Target;
import org.springframework.scheduling.annotation.Scheduled;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pod exec WS 中继：前端 ⇄ platform-api ⇄ k8s-server /ws/pod/exec。
 * <p>
 * 浏览器侧握手只能走 query（浏览器 WS 不能自定义请求头），token 取 query access_token，经既有 JWT 安全链。
 * 按已授权的入口连接上游，剔除 access_token 和旧 scope 参数，
 * **但 access_token 不跟着去** —— 见下。
 *
 * <p><b>为什么上游那一跳必须把 token 挪到 Authorization 头</b>（2026-10-09 修）：
 * Tomcat WS 客户端构造握手请求时，请求行（含 query）用的是 **4KB 固定缓冲**，而 header 走
 * {@code putWithExpand} 会自动扩容。admin 的权限闭包（data.permissions 装全部 code）已让 token 长到
 * ~6.4KB，把它塞进 query 必然 {@code BufferOverflowException}（{@code WsWebSocketContainer.createRequest}
 * 的 query 那一行），exec 直接连不上。挪到 header 后该跳不再有 4KB 上限，且
 * k8s-server 的 {@code QueryParameterBearerTokenResolver} 本就 header 优先。
 * 附带收益：token 不再出现在 k8s-server 及任何网关的 access log 里（URL 会被记，header 不会）。
 *
 * <p><b>心跳</b>（网关计划 Task 8）：浏览器每 25s 发 {@code {"type":"ping"}}，本中继直接回 {@code {"type":"pong"}}，
 * <b>不转发</b>给 k8s-server。作用是让 nginx / 网关 / LB 这几跳都看到流量（常见 LB 空闲上限 60s），
 * 并让前端能判活（60s 收不到任何帧就当断线）。ping 到不了 kubelet，它的 streaming 空闲上限（默认 4h）不受影响。
 */
@Slf4j
@Component
public class PodExecRelayHandler extends AbstractWebSocketHandler {

    // 兼容握手完成后立即发送尺寸和输入的客户端，等待区只属于本次连接。
    private static final int MAX_PENDING_FRAMES = 16;
    private static final int MAX_PENDING_CHARS = 16 * 1024;
    private final Map<String, RelayUpstreamHandler> relays = new ConcurrentHashMap<>();
    private final PodExecHandshakeInterceptor authorization;
    private final StandardWebSocketClient wsClient = new StandardWebSocketClient();
    private final JsonMapper jsonMapper;

    @Value("${k8s.server.url:http://127.0.0.1:8080}")
    private String k8sServerUrl;

    public PodExecRelayHandler(JsonMapper jsonMapper, PodExecHandshakeInterceptor authorization) {
        this.authorization = authorization;
        this.jsonMapper = jsonMapper;
    }

    /** 浏览器握手后，按已授权的目标建立上游连接。只有执行面能够确认终端已就绪。 */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Target target = (Target) session.getAttributes().get("terminalTarget");
        String token = (String) session.getAttributes().remove("terminalBearer");
        if (target == null || token == null) {
            // 浏览器握手地址可能带凭据，拒绝时只记录会话标识。
            log.warn("exec 中继拒绝：缺少认证信息 session={}", session.getId());
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        log.info("终端握手通过 session={} {}", session.getId(), target);
        // 先登记浏览器，握手期间收到的输入和撤权通知才能归属到同一条连接。
        RelayUpstreamHandler relay = registerBrowser(session);
        try {
            String upstreamUrl = buildUpstreamUrl(k8sServerUrl, session.getUri(), target.route());
            WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
            headers.add(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            headers.set(AuditHeaders.REQUEST, AuditTrail.validId(
                    session.getHandshakeHeaders().getFirst(AuditHeaders.REQUEST)));
            // 上游在自己的建立回调中配对，Future 可能晚于首帧甚至关闭事件，只处理建连失败。
            wsClient.execute(relay, headers, URI.create(upstreamUrl)).whenComplete((upstream, err) -> {
                if (err != null || upstream == null) {
                    relay.openFailed(err);
                }
            });
        } catch (RuntimeException e) {
            relay.openFailed(e);
        }
    }

    /** 浏览器和上游共用一个会话对象，关闭后不能由迟到的握手重新登记。 */
    RelayUpstreamHandler registerBrowser(WebSocketSession browser) {
        RelayUpstreamHandler relay = new RelayUpstreamHandler(browser);
        relays.put(browser.getId(), relay);
        return relay;
    }

    /** 心跳由中继直接回复，普通消息按收到的顺序转发给当前上游。 */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if (isControlFrame(message.getPayload(), "ping")) {
            sendJson(session, Map.of("type", "pong"));
            return;
        }
        RelayUpstreamHandler relay = relays.get(session.getId());
        if (relay == null) {
            return;
        }
        try {
            relay.forward(message);
        } catch (IOException | RuntimeException e) {
            log.debug("exec 中继上行失败 session={}，异常类型={}", session.getId(), e.getClass().getSimpleName());
            relay.close(CloseStatus.SERVER_ERROR);
        }
    }

    /** 浏览器关闭时同时撤销未完成的配对。 */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        RelayUpstreamHandler relay = relays.get(session.getId());
        if (relay != null) {
            relay.close(status);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("exec 中继浏览器侧传输错误 session={}，异常类型={}", session.getId(), exception.getClass().getSimpleName());
        afterConnectionClosed(session, CloseStatus.SERVER_ERROR);
    }

    /** 服务停止时释放已连接和仍在握手的会话。 */
    @PreDestroy
    public void shutdown() {
        relays.values().forEach(relay -> relay.close(CloseStatus.GOING_AWAY));
    }

    /** 一个浏览器会话只配对一次。等待中的帧、上游发送和退出清理按会话串行处理。 */
    final class RelayUpstreamHandler extends AbstractWebSocketHandler {
        private final WebSocketSession browser;
        private final Queue<TextMessage> pending = new ArrayDeque<>();
        private int pendingChars;
        private WebSocketSession upstream;
        private boolean ready;

        private RelayUpstreamHandler(WebSocketSession browser) {
            this.browser = browser;
        }

        /** 旧客户端可能在上游握手完成前发送首帧，超出等待区上限时明确断开，不截断用户输入。 */
        private synchronized void forward(TextMessage message) throws IOException {
            if (relays.get(browser.getId()) != this || !browser.isOpen()) {
                return;
            }
            if (ready) {
                upstream.sendMessage(message);
                return;
            }
            int length = message.getPayload().length();
            if (pending.size() >= MAX_PENDING_FRAMES || length > MAX_PENDING_CHARS - pendingChars) {
                throw new IOException("终端握手期间待发消息过多");
            }
            pending.add(message);
            pendingChars += length;
        }

        /** 在可能收到执行面的第一帧之前完成配对，浏览器已关闭或撤权时直接关闭迟到的连接。 */
        @Override
        public synchronized void afterConnectionEstablished(WebSocketSession session) {
            if (relays.get(browser.getId()) != this || !browser.isOpen()) {
                closeQuietly(session, CloseStatus.GOING_AWAY);
                return;
            }
            upstream = session;
        }

        /** 上游 WebSocket 打开后还要建立容器执行连接，只有 ready 才能释放同一会话的待发帧。 */
        private synchronized boolean activate(WebSocketSession session) throws IOException {
            if (ready || upstream != session || relays.get(browser.getId()) != this || !browser.isOpen()) {
                return false;
            }
            while (!pending.isEmpty()) {
                upstream.sendMessage(pending.remove());
            }
            pendingChars = 0;
            ready = true;
            return true;
        }

        /** ready、文件分块和退出消息均按执行面的原始顺序转发。 */
        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            if (relays.get(browser.getId()) != this || !browser.isOpen()) {
                return;
            }
            try {
                // 先按序发完等待中的帧，再通知浏览器开放新输入。下载帧和终端输出直接下行。
                if (isControlFrame(message.getPayload(), "ready") && !activate(session)) {
                    return;
                }
                synchronized (browser) {
                    browser.sendMessage(message);
                }
            } catch (IOException | RuntimeException e) {
                log.debug("exec 中继转发失败 session={}，异常类型={}", browser.getId(), e.getClass().getSimpleName());
                close(CloseStatus.SERVER_ERROR);
            }
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            close(status != null ? status : CloseStatus.NORMAL);
        }

        @Override
        public void handleTransportError(WebSocketSession session, Throwable exception) {
            log.debug("exec 中继上游传输错误 session={}，异常类型={}", browser.getId(), exception.getClass().getSimpleName());
            close(CloseStatus.SERVER_ERROR);
        }

        private void openFailed(Throwable cause) {
            if (relays.get(browser.getId()) != this) {
                return;
            }
            // 握手异常可能带有完整地址或请求头，只记录错误类型。
            log.warn("终端中继连接失败 session={} type={}", browser.getId(),
                    cause == null ? "no-session" : cause.getClass().getSimpleName());
            sendJson(browser, Map.of("type", "error", "message", "exec 通道建立失败"));
            close(CloseStatus.SERVER_ERROR);
        }

        /** 只由成功移除记录的一方负责关闭，防止两端的关闭回调互相触发。 */
        private void close(CloseStatus status) {
            WebSocketSession connected;
            synchronized (this) {
                if (!relays.remove(browser.getId(), this)) {
                    return;
                }
                pending.clear();
                connected = upstream;
            }
            if (connected != null) {
                closeQuietly(connected, status);
            }
            closeQuietly(browser, status);
            log.info("终端关闭 session={} status={}", browser.getId(), status.getCode());
        }
    }

    /** 每轮重新读取终端权限，复查未通过或查询异常时连同等待中的消息一起清理。 */
    @Scheduled(fixedDelay = 15000)
    public void recheckTerminals() {
        Map<PodExecHandshakeInterceptor.Identity, AuthorizationView> round = new HashMap<>();
        for (RelayUpstreamHandler relay : relays.values()) {
            WebSocketSession browser = relay.browser;
            boolean allowed;
            try {
                // 同一轮按用户复用权限视图，仍逐个核对原握手目标的分配关系。
                Target target = (Target) browser.getAttributes().get("terminalTarget");
                allowed = browser.isOpen() && authorization.allowed(target, round);
            } catch (RuntimeException failure) {
                log.warn("终端权限复查失败 session={}", browser.getId(), FailureDiagnostics.diagnostic(failure));
                allowed = false;
            }
            if (!allowed) {
                relay.close(CloseStatus.POLICY_VIOLATION);
            }
        }
    }

    /** 上游路径由终端路由决定。查询串去掉 access_token 和旧 scope，令牌通过请求头传递。 */
    static String buildUpstreamUrl(String k8sServerUrl, URI browserUri, PodTerminalRoute route) {
        String base = k8sServerUrl.startsWith("https://")
                ? "wss://" + k8sServerUrl.substring(8)
                : "ws://" + k8sServerUrl.replaceFirst("^http://", "");
        String rest = queryWithoutToken(browserUri == null ? null : browserUri.getRawQuery());
        return base + route.path() + (rest.isEmpty() ? "" : "?" + rest);
    }

    /** 认证令牌走请求头，客户端传入的旧 scope 字段不再转发。 */
    static String queryWithoutToken(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            if ("scope".equals(key) || QueryParameterBearerTokenResolver.QUERY_PARAM.equals(key)) {
                continue;
            }
            if (pair.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(pair);
        }
        return sb.toString();
    }

    /** 只对短控制帧检查 type，不能把普通输出或解析失败的消息当成心跳或就绪通知。 */
    private boolean isControlFrame(String payload, String type) {
        if (payload == null || payload.length() > 64 || !payload.contains(type)) {
            return false;
        }
        try {
            JsonNode node = jsonMapper.readTree(payload);
            return node.isObject() && type.equals(node.path("type").asString(null));
        } catch (Exception e) {
            return false;
        }
    }

    private void sendJson(WebSocketSession session, Map<String, Object> payload) {
        try {
            synchronized (session) {
                session.sendMessage(new TextMessage(jsonMapper.writeValueAsString(payload)));
            }
        } catch (Exception e) {
            log.debug("exec 中继控制帧发送失败 session={}，异常类型={}", session.getId(), e.getClass().getSimpleName());
        }
    }

    /** 关闭时只传递可发送的状态码，避免将对端的异常详情带到另一侧。 */
    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (!session.isOpen()) {
                return;
            }
            // 未指定状态时正常关闭。保留码仅表示本地观察到的异常，不能写入关闭帧。
            CloseStatus outgoing = switch (status.getCode()) {
                case 1005 -> CloseStatus.NORMAL;
                case 1004, 1006, 1015 -> CloseStatus.SERVER_ERROR;
                default -> new CloseStatus(status.getCode());
            };
            session.close(outgoing);
        } catch (IOException | RuntimeException e) {
            // 一端关闭失败时仍须继续回收另一端。
            log.debug("关闭终端中继连接失败 session={}，异常类型={}", session.getId(), e.getClass().getSimpleName());
        }
    }

}
