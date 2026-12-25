package com.coding.platformapi.components;

import com.coding.common.audit.AuditHeaders;
import com.coding.common.audit.AuditTrail;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.QueryParameterBearerTokenResolver;
import jakarta.annotation.PreDestroy;
import com.coding.common.components.permission.PodTerminalRoute;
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
import java.util.HashMap;
import java.util.Map;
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

    private final Map<String, WebSocketSession> browsers = new ConcurrentHashMap<>();
    private final PodExecHandshakeInterceptor authorization;
    private final StandardWebSocketClient wsClient = new StandardWebSocketClient();

    private final JsonMapper jsonMapper;

    /**浏览器 sessionId → 上游 k8s-server session */
    private final Map<String, WebSocketSession> upstreams = new ConcurrentHashMap<>();

    @Value("${k8s.server.url:http://127.0.0.1:8080}")
    private String k8sServerUrl;

    public PodExecRelayHandler(JsonMapper jsonMapper, PodExecHandshakeInterceptor authorization) {
        this.authorization = authorization;
        this.jsonMapper = jsonMapper;
    }

    /** 在握手成功后接入终端会话。 */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Target target = (Target) session.getAttributes().get("terminalTarget");
        String token = (String) session.getAttributes().remove("terminalBearer");
        if (target == null || token == null) {
            //⚠️ 不打 session.getUri()：浏览器那次握手的 URL 里就带着 access_token，打日志即泄露
            log.warn("exec 中继拒绝：缺少 access_token（session={}）", session.getId());
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        browsers.put(session.getId(), session);
        log.info("终端握手通过 session={} {}", session.getId(), target);
        String upstreamUrl = buildUpstreamUrl(k8sServerUrl, session.getUri(), target.route());
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        headers.add(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        headers.set(AuditHeaders.REQUEST, AuditTrail.validId(
                session.getHandshakeHeaders().getFirst(AuditHeaders.REQUEST)));
        wsClient.execute(new RelayUpstreamHandler(session), headers, URI.create(upstreamUrl))
                .whenComplete((upstream, err) -> {
                    if (err != null || upstream == null) {
                        log.warn("终端中继连接失败 session={}", session.getId());
                        sendJson(session, Map.of("type", "error", "message", "exec 通道建立失败"));
                        closeQuietly(session, CloseStatus.SERVER_ERROR);
                        return;
                    }
                    registerUpstream(session.getId(), upstream);
                    if (!session.isOpen()) {
                        closeUpstream(session.getId(), CloseStatus.GOING_AWAY);
                    }
                });
    }

    /** 浏览器 session 与上游 session 配对（上游握手成功后调用） */
    void registerUpstream(String browserSessionId, WebSocketSession upstream) {
        upstreams.put(browserSessionId, upstream);
    }

    /** 解析终端会话中的文本消息并分派处理。 */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if (isPing(message.getPayload())) {
            // 上游没连上也回：握手慢不该被前端当成断线
            sendJson(session, Map.of("type", "pong"));
            return;
        }
        WebSocketSession upstream = upstreams.get(session.getId());
        if (upstream == null || !upstream.isOpen()) {
            return;
        }
        try {
            synchronized (upstream) {
                upstream.sendMessage(new TextMessage(message.getPayload()));
            }
        } catch (IOException e) {
            log.debug("exec 中继上行失败: {}", e.getMessage());
            closeQuietly(session, CloseStatus.SERVER_ERROR);
        }
    }

    /** 连接关闭后释放关联会话。 */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        browsers.remove(session.getId());
        log.info("终端关闭 session={} status={} {}", session.getId(), status.getCode(), session.getAttributes().get("terminalTarget"));
        closeUpstream(session.getId(), status);
    }

    /** 处理终端传输错误并结束关联连接。 */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        log.debug("exec 中继浏览器侧传输错误: {}", exception.getMessage());
        closeUpstream(session.getId(), CloseStatus.SERVER_ERROR);
        closeQuietly(session, CloseStatus.SERVER_ERROR);
    }

    /** 服务停止时清理终端连接。 */
    @PreDestroy
    public void shutdown() {
        upstreams.keySet().forEach(id -> closeUpstream(id, CloseStatus.GOING_AWAY));
    }

    /**上游 handler：消息转发回浏览器，关闭/错误联动 */
    private final class RelayUpstreamHandler extends AbstractWebSocketHandler {
        private final WebSocketSession browser;

        private RelayUpstreamHandler(WebSocketSession browser) {
            this.browser = browser;
        }

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            if (!browser.isOpen()) {
                return;
            }
            try {
                synchronized (browser) {
                    browser.sendMessage(new TextMessage(message.getPayload()));
                }
            } catch (IOException e) {
                log.debug("exec 中继下行失败: {}", e.getMessage());
                closeQuietly(browser, CloseStatus.SERVER_ERROR);
            }
        }

        /** 连接关闭后释放关联会话。 */
        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            upstreams.remove(browser.getId(), session);
            closeQuietly(browser, status != null ? status : CloseStatus.NORMAL);
        }

        /** 处理终端传输错误并结束关联连接。 */
        @Override
        public void handleTransportError(WebSocketSession session, Throwable exception) {
            log.debug("exec 中继上游传输错误: {}", exception.getMessage());
            upstreams.remove(browser.getId(), session);
            closeQuietly(browser, CloseStatus.SERVER_ERROR);
        }
    }

    private void closeUpstream(String browserSessionId, CloseStatus status) {
        WebSocketSession upstream = upstreams.remove(browserSessionId);
        if (upstream != null) {
            closeQuietly(upstream, status);
        }
    }

    /** 每轮重新读取终端权限。复查未通过或抛出运行时异常时，关闭浏览器和上游两端连接。 */
    @Scheduled(fixedDelay = 15000)
    public void recheckTerminals() {
        HashMap<PodExecHandshakeInterceptor.Identity, AuthorizationView> round =
                new HashMap<PodExecHandshakeInterceptor.Identity, AuthorizationView>();
        browsers.forEach((id, session) -> {
            try {
                if (session.isOpen() && authorization.allowed((Target) session.getAttributes().get("terminalTarget"), round)) {
                    return;
                }
            } catch (RuntimeException failure) {
                log.warn("终端权限复查失败 session={}", id);
            }
            closeUpstream(id, CloseStatus.POLICY_VIOLATION);
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            browsers.remove(id, session);
        });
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

    /** 只认 {@code {"type":"ping"}}；不是 JSON / 解析失败一律当普通帧（照转发，不能因此断开） */
    private boolean isPing(String payload) {
        if (payload == null || payload.length() > 64 || !payload.contains("ping")) {
            return false;
        }
        try {
            JsonNode node = jsonMapper.readTree(payload);
            return node.isObject() && "ping".equals(node.path("type").asString(null));
        } catch (Exception e) {
            return false;
        }
    }

    private void sendJson(WebSocketSession session, Map<String, Object> payload) {
        try {
            byte[] bytes = jsonMapper.writeValueAsBytes(payload);
            synchronized (session) {
                session.sendMessage(new TextMessage(new String(bytes, StandardCharsets.UTF_8)));
            }
        } catch (Exception e) {
            log.debug("exec 中继错误帧发送失败: {}", e.getMessage());
        }
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        // 关闭会话时忽略 I/O 失败，不让清理异常覆盖原处理结果。
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (IOException ignored) {
        }
    }

}
