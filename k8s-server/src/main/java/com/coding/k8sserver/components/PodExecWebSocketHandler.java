package com.coding.k8sserver.components;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.AuditHeaders;
import com.coding.common.audit.AuditTrail;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.data.mapper.system.PlatformAuditLogMapper;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.common.components.permission.PodTerminalRoute;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pod exec 终端 WebSocket。中继通过 Authorization 请求头传递用户 JWT。
 * 由注册的路径决定租户或集群身份，禁止按查询参数提升权限。
 * 文本帧 JSON 协议：
 * <ul>
 *   <li>C→S: {"type":"input","data":"..."} / {"type":"resize","cols":N,"rows":M}</li>
 *   <li>S→C: {"type":"output","data":"..."} / {"type":"exit","code":N} / {"type":"error","message":"..."}</li>
 * </ul>
 * <p>
 * 实现 {@link AccessBoundaryAware} 声明 {@code TENANT}：握手请求也会过
 * {@code BoundaryAuthorizationManager}，而它的 handler 是
 * {@code WebSocketHttpRequestHandler}（包装本对象）——该管理器会拆包后读本声明。
 * 不声明则握手被 403（fail-closed）。边界本身仍在 handler 内做（见
 * {@link ResourceAccessResolver#requireTenantScope} 和集群管理员检查）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PodExecWebSocketHandler extends TextWebSocketHandler implements AccessBoundaryAware {

    /**握手期由 {@code HandshakeInterceptor} 存入 session attributes 的认证身份。
     * afterConnectionEstablished 跑在 WS worker 线程、thread-local SecurityContext 为空，只能从这里取。 */
    public static final String ATTR_AUTH = "k8s.exec.auth";

    private final KubernetesClientFactory clientFactory;
    private final ResourceAccessResolver accessResolver;
    private final JsonMapper jsonMapper;
    private final PlatformAuditLogMapper audits;

    /**
     * 终端会话所持有的执行连接、输入流和关闭状态。
     *
     * @param watch 容器命令执行连接
     * @param stdin 发送到容器的标准输入
     * @param closed 连接关闭标记
     * @param session 终端的 WebSocket 会话
     * @param tenantId 租户标识
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     */
    private record ExecState(ExecWatch watch, StdinStream stdin, AtomicBoolean closed, WebSocketSession session,
                             String tenantId, String clusterId, String namespace) {
    }

    private final Map<String, ExecState> states = new ConcurrentHashMap<>();

    /**租户边界：exec 的目标命名空间在公司表三元组校验之内（见类注释）。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.TENANT;
    }

    /** 在握手成功后接入终端会话。 */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        PlatformAuditLog row = new PlatformAuditLog();
        row.setOccurredAt(new Date());
        row.setResult("FAILED");
        row.setAction(AuditAction.TERMINAL_CONNECT);
        row.setActorUsername("unknown");
        Authentication auth = (Authentication) session.getAttributes().get(ATTR_AUTH);
        PodTerminalRoute route = (PodTerminalRoute) session.getAttributes().get("terminalRoute");
        if (auth != null) {
            row.setActorUsername(auth.getName());
        }
        try (AuditTrail ignored = AuditTrail.open(session.getHandshakeHeaders().getFirst(AuditHeaders.REQUEST), null)) {
            try {
                connect(session,row,auth,route);
            } finally {
                AuditTrail.apply(row);
                AuditTrail.mode(row, auth, route == PodTerminalRoute.TENANT ? "current" : null);
                try { audits.insert(row); } catch (Exception e) { log.warn("终端审计记录失败",e); }
            }
        }
    }

    /** 将终端会话连接到目标容器。 */
    private void connect(WebSocketSession session, PlatformAuditLog row, Authentication auth, PodTerminalRoute route) {
        String tenantId;
        String clusterId;
        String namespace;
        String name;
        String container;
        int cols;
        int rows;
        try {
            Map<String, String> q = queryParams(session.getUri());
            tenantId = q.get("tenantId");
            clusterId = require(q, "clusterId");
            namespace = require(q, "namespace");
            name = require(q, "name");
            container = q.get("container");
            cols = parseInt(q.get("cols"), 80);
            rows = parseInt(q.get("rows"), 24);

            row.setTargetName(name);
            row.setClusterId(clusterId);
            row.setNamespace(namespace);
            if (q.get("download") != null) {
                row.setAction(AuditAction.TERMINAL_DOWNLOAD);
            }
            KubernetesClient client;
            String checkedTenant = null;
            if (route == PodTerminalRoute.CLUSTER) {
                accessResolver.assertClusterAdmin(auth, clusterId);
                accessResolver.resolveNamespacedAccess(auth, tenantId, clusterId, namespace);
                client = clientFactory.getAdminClient(clusterId);
            } else if (route == PodTerminalRoute.TENANT) {
                checkedTenant = accessResolver.requireTenantScope(auth, tenantId, clusterId, namespace);
                AuditTrail.target(checkedTenant,clusterId,namespace);
                client = clientFactory.getTenantClient(clusterId, checkedTenant);
            } else {
                throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
            }

            ContainerResource pod = client.pods().inNamespace(namespace).withName(name)
                    .inContainer(container);

            StdinStream stdin = new StdinStream();
            AtomicBoolean closed = new AtomicBoolean(false);
            OutputStream sink = new WsSink(session, closed);

            //优先 bash（交互体验更好、常读 .bashrc 落到应用目录），容器没有则退回 sh。
            //用 sh -c 探测后 exec 替换成目标 shell：exec 使目标 shell 成为前台进程，
            //TTY/信号/退出码照常透传；落地目录仍由容器 shell rc 决定（与 kubectl 直接进 bash 一致）。
            String shellCmd = "if command -v bash >/dev/null 2>&1; then exec bash; else exec sh; fi";

            String file = q.get("download");
            AtomicLong fileBytes = new AtomicLong();
            ExecWatch watch;
            if (file != null) {
                if (!file.startsWith("/") || file.indexOf('\0') >= 0) {
                    throw new IllegalArgumentException("请输入容器内文件的绝对路径");
                }
                // 路径作为独立 argv 传入。关闭 TTY，stderr 不混入文件内容。
                OutputStream fileSink = new OutputStream() {
                    @Override
                    public void write(int value) {
                        write(new byte[]{(byte) value}, 0, 1);
                    }
                    @Override
                    public void write(byte[] data, int offset, int length) {
                        while (length > 0) {
                            int size = Math.min(length, 3072);
                            byte[] part = Arrays.copyOfRange(data, offset, offset + size);
                            sendJson(session, Map.of("type", "file", "data",
                                    Base64.getEncoder().encodeToString(part)), closed);
                            fileBytes.addAndGet(size);
                            offset += size;
                            length -= size;
                        }
                    }
                };
                watch = pod.writingOutput(fileSink).writingError(OutputStream.nullOutputStream())
                        .exec("sh", "-c", "test -f \"$1\" && exec cat \"$1\"", "download", file);
            } else {
                watch = pod.readingInput(stdin).writingOutput(sink).writingError(sink)
                        .withTTY().exec("sh", "-c", shellCmd);
            }
            row.setResult("SUCCESS");
            log.info("Pod 终端已打开 session={} user={} route={} tenant={} cluster={} ns={} pod={} container={} action={}",
                    session.getId(), auth.getName(), route, checkedTenant, clusterId, namespace, name, container,
                    file == null ? "exec" : "download");
            states.put(session.getId(), new ExecState(watch, stdin, closed, session, checkedTenant, clusterId, namespace));
            if (file == null && cols > 0 && rows > 0) {
                watch.resize(cols, rows);
            }
            watch.exitCode().whenComplete((code, err) -> {
                sendJson(session, Map.of("type", "exit", "code", code == null ? -1 : code, "bytes", fileBytes.get()), closed);
                cleanup(session.getId());
            });
        } catch (CloudPlatformException e) {
            row.setResult("DENIED");
            log.warn("Pod exec 拒绝：{}/{} {}", session.getRemoteAddress(), session.getId(), e.getMessage());
            sendJson(session, Map.of("type", "error", "message", e.getMessage() == null ? "边界校验失败" : e.getMessage()), new AtomicBoolean(false));
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
        } catch (Exception e) {
            log.error("Pod exec 建立失败：{}", session.getId(), e);
            sendJson(session, Map.of("type", "error", "message", "exec 建立失败: " + e.getMessage()), new AtomicBoolean(false));
            closeQuietly(session, CloseStatus.SERVER_ERROR);
        }
    }

    /** 解析终端会话中的文本消息并分派处理。 */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        ExecState state = states.get(session.getId());
        if (state == null || state.closed().get()) {
            return;
        }
        try {
            JsonNode node = jsonMapper.readTree(message.getPayload());
            String type = node.path("type").asText("");
            switch (type) {
                case "input" -> {
                    byte[] bytes = node.path("data").asText("").getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > 0) {
                        //StdinStream.writeBytes 非阻塞（内部加锁追加缓冲），直接在 WS 消息线程写即可
                        state.stdin().writeBytes(bytes);
                    }
                }
                case "resize" -> {
                    int cols = node.path("cols").asInt(0);
                    int rows = node.path("rows").asInt(0);
                    if (cols > 0 && rows > 0) {
                        state.watch().resize(cols, rows);
                    }
                }
                default -> log.debug("忽略未知 exec 消息类型: {}", type);
            }
        } catch (Exception e) {
            log.warn("exec 消息解析失败：{}", e.getMessage());
        }
    }

    /** 连接关闭后释放关联会话。 */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        cleanup(session.getId());
    }

    /** 处理终端传输错误并结束关联连接。 */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("exec WS 传输错误 {}: {}", session.getId(), exception.getMessage());
        cleanup(session.getId());
    }

    private void cleanup(String sessionId) {
        ExecState state = states.remove(sessionId);
        if (state == null) {
            return;
        }
        state.closed().set(true);
        try {
            state.watch().close();
        } catch (Exception e) {
            log.debug("exec 关闭异常: {}", e.getMessage());
        }
    }

    /** 服务停止时清理终端连接。 */
    @PreDestroy
    public void shutdown() {
        states.keySet().forEach(this::cleanup);
    }

    /** 清理过期的终端会话。 */
    @Scheduled(fixedDelay = 1000)
    public void closeExpiredSessions() {
        for (ExecState state : states.values()) {
            if (state.tenantId() == null) {
                continue;
            }
            try {
                if (accessResolver.mayAccessNamespace(state.tenantId(), state.clusterId(), state.namespace())) {
                    continue;
                }
            } catch (RuntimeException ex) {
                log.warn("无法确认终端授权，关闭会话 {}", state.session().getId());
            }
            cleanup(state.session().getId());
            closeQuietly(state.session(), CloseStatus.POLICY_VIOLATION);
        }
    }

    // ==================== 消息发送（WebSocketSession 非线程安全，统一加锁） ====================

    /**exec stdout/stderr → WS output 帧的 OutputStream 适配 */
    private final class WsSink extends OutputStream {
        private final WebSocketSession session;
        private final AtomicBoolean closed;

        private WsSink(WebSocketSession session, AtomicBoolean closed) {
            this.session = session;
            this.closed = closed;
        }

        /** 将终端输出字节发送给当前 WebSocket 会话。 */
        @Override
        public void write(int b) {
            sendOutput(session, new byte[]{(byte) b}, closed);
        }

        /** 将终端输出字节发送给当前 WebSocket 会话。 */
        @Override
        public void write(byte[] b, int off, int len) {
            sendOutput(session, Arrays.copyOfRange(b, off, off + len), closed);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /**exec stdin 输入流。fabric8 的 {@code InputStreamPumper} 靠 {@code available()} 每 50ms 轮询取数，
     * exec 关闭时靠中断 pumper 线程停止（不依赖 EOF）。故只需 {@code available()} 准确返回当前缓冲字节数（非阻塞）、
     * {@code read} 在 available()>0 时读出缓冲即可。写来自 WS 消息线程、读来自 fabric8 单线程 pumper，用一把锁串行化；
     * writeBytes 非阻塞，无需独立写入线程。刻意不用 PipedInputStream（fabric8 checkForPiped 会拒绝）。 */
    private static final class StdinStream extends InputStream {
        private final Object lock = new Object();
        private byte[] buf = new byte[8192];
        private int len;

        /**WS 消息线程追加 stdin 数据（非阻塞） */
        void writeBytes(byte[] data) {
            synchronized (lock) {
                if (len + data.length > buf.length) {
                    int cap = buf.length;
                    while (cap < len + data.length) {
                        cap <<= 1;
                    }
                    byte[] grown = new byte[cap];
                    System.arraycopy(buf, 0, grown, 0, len);
                    buf = grown;
                }
                System.arraycopy(data, 0, buf, len, data.length);
                len += data.length;
            }
        }

        /** 在输入锁保护下读取当前可用字节数。 */
        @Override
        public int available() {
            synchronized (lock) {
                return len;
            }
        }

        /** 在会话输入锁内读取终端输入，处理缓冲区耗尽和流结束。 */
        @Override
        public int read(byte[] b, int off, int length) {
            synchronized (lock) {
                if (len == 0) {
                    return -1; //fabric8 仅在 available()>0 时调用；兜底
                }
                int n = Math.min(length, len);
                System.arraycopy(buf, 0, b, off, n);
                System.arraycopy(buf, n, buf, 0, len - n);
                len -= n;
                return n;
            }
        }

        /** 在会话输入锁内读取终端输入，处理缓冲区耗尽和流结束。 */
        @Override
        public int read() {
            synchronized (lock) {
                if (len == 0) {
                    return -1;
                }
                int b = buf[0] & 0xff;
                System.arraycopy(buf, 1, buf, 0, len - 1);
                len -= 1;
                return b;
            }
        }
    }

    private void sendOutput(WebSocketSession session, byte[] bytes, AtomicBoolean closed) {
        if (closed.get() || !session.isOpen()) {
            return;
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        sendJson(session, Map.of("type", "output", "data", text), closed);
    }

    private void sendJson(WebSocketSession session, Map<String, Object> payload, AtomicBoolean closed) {
        if (closed.get() || !session.isOpen()) {
            return;
        }
        try {
            byte[] bytes = jsonMapper.writeValueAsBytes(payload);
            synchronized (session) {
                session.sendMessage(new TextMessage(new String(bytes, StandardCharsets.UTF_8)));
            }
        } catch (Exception e) {
            log.debug("exec 消息发送失败: {}", e.getMessage());
        }
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        // 关闭会话时忽略 I/O 失败，不让清理异常覆盖原处理结果。
        try {
            session.close(status);
        } catch (IOException ignored) {
        }
    }

    // ==================== query 解析 ====================

    private Map<String, String> queryParams(URI uri) {
        Map<String, String> params = new HashMap<>();
        String query = uri.getRawQuery();
        if (query == null) {
            return params;
        }
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx <= 0) {
                continue;
            }
            // 单个参数解码失败时跳过该项，继续解析其余参数。
            try {
                params.put(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return params;
    }

    private String require(Map<String, String> params, String key) {
        String value = params.get(key);
        if (!StringUtils.hasText(value)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少参数: " + key);
        }
        return value;
    }

    private int parseInt(String value, int defaultValue) {
        if (!StringUtils.hasText(value)) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

}
