package com.coding.k8sserver.components;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.AuditHeaders;
import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.FailureDiagnostics;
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
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pod exec 终端 WebSocket。中继通过 Authorization 请求头传递用户 JWT。
 * 由注册的路径决定租户或集群身份，禁止按查询参数提升权限。
 * 文本帧 JSON 协议：
 * <ul>
 *   <li>C→S: {"type":"input","data":"..."} / {"type":"resize","cols":N,"rows":M}</li>
 *   <li>交互终端就绪后发送 {"type":"ready"}，文本使用 output 帧，文件下载使用 Base64 的 file 帧。</li>
 *   <li>S→C: {"type":"exit","code":N,"bytes":N} / {"type":"error","message":"..."}</li>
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
     * @param stdin 发送到容器的标准输入，文件下载为 null
     * @param closed 连接关闭标记
     * @param session 终端的 WebSocket 会话
     * @param tenantId 租户标识
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     */
    private record ExecState(ExecWatch watch, StdinStream stdin, AtomicBoolean closed, WebSocketSession session,
                             String tenantId, String clusterId, String namespace) {
        /** 初始尺寸和后续窗口变化遵循相同条件，文件下载从不调整 TTY。 */
        private void resize(int cols, int rows) {
            if (stdin != null && cols > 0 && rows > 0) {
                watch.resize(cols, rows);
            }
        }
    }

    private final Map<String, ExecState> states = new ConcurrentHashMap<>();

    /**租户边界：exec 的目标命名空间在公司表三元组校验之内（见类注释）。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.TENANT;
    }

    /**
     * 终端或文件下载的目标和参数。身份由握手路由决定。
     *
     * @param tenantId 请求提供的租户，仅用于核对
     * @param clusterId 目标集群
     * @param namespace 目标命名空间
     * @param pod 目标 Pod
     * @param container 容器名称
     * @param cols 初始终端列数
     * @param rows 初始终端行数
     * @param download 下载路径，未提供时打开交互终端
     */
    private record ExecRequest(String tenantId, String clusterId, String namespace, String pod, String container,
                               int cols, int rows, String download) {
    }

    /**
     * 已通过访问校验的执行目标。
     *
     * @param container 使用当前路由对应的凭据定位的容器
     * @param tenantId 需持续复查分配关系的租户，集群管理员路由为 null
     */
    private record ExecTarget(ContainerResource container, String tenantId) {
    }

    /** 在握手成功后接入终端会话，每次建连尝试记录一条审计。 */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        PlatformAuditLog row = new PlatformAuditLog();
        row.setOccurredAt(new Date());
        row.setResult("FAILED");
        row.setAction(AuditAction.TERMINAL_CONNECT);
        Authentication auth = (Authentication) session.getAttributes().get(ATTR_AUTH);
        PodTerminalRoute route = (PodTerminalRoute) session.getAttributes().get("terminalRoute");
        row.setActorUsername(auth == null ? "unknown" : auth.getName());
        // WebSocket 工作线程使用握手保存的身份，在本次请求的审计上下文关闭前记录执行目标。
        try (AuditTrail ignored = AuditTrail.open(session.getHandshakeHeaders().getFirst(AuditHeaders.REQUEST), null)) {
            try {
                connect(session, row, auth, route);
            } finally {
                recordAudit(row, auth, route);
            }
        }
    }

    private void recordAudit(PlatformAuditLog row, Authentication auth, PodTerminalRoute route) {
        AuditTrail.apply(row);
        AuditTrail.mode(row, auth, route == PodTerminalRoute.TENANT ? "current" : null);
        try {
            audits.insert(row);
        } catch (Exception e) {
            log.warn("终端审计记录失败", FailureDiagnostics.diagnostic(e));
        }
    }

    /** 连接到目标容器。只有初始化和退出监听都完成后，交互终端才允许客户端输入。 */
    private void connect(WebSocketSession session, PlatformAuditLog row, Authentication auth, PodTerminalRoute route) {
        String id = session.getId();
        try {
            // 缺少必填参数时已向客户端报告错误，不再访问集群。
            ExecRequest request = readRequest(session, row);
            if (request == null) {
                return;
            }
            // 先确认访问边界，再验证下载路径。两种执行方式使用相同的路由身份。
            ExecTarget target = resolveTarget(request, auth, route);
            String file = request.download();
            if (file != null && (!file.startsWith("/") || file.indexOf('\0') >= 0)) {
                fail(session, "请输入容器内文件的绝对路径", CloseStatus.SERVER_ERROR);
                return;
            }

            AtomicBoolean closed = new AtomicBoolean();
            StdinStream stdin = file == null ? new StdinStream() : null;
            WsSink terminal = file == null ? new WsSink(session, closed) : null;
            FileSink download = file == null ? null : new FileSink(session, closed);
            // 交互终端合并标准输出和错误；文件下载不使用终端输入或 TTY。
            ExecWatch watch = file == null
                    ? openTerminal(target.container(), stdin, terminal)
                    : openDownload(target.container(), file, download);

            // 先登记连接，保证初始化异常、撤权和浏览器断开都能释放刚创建的执行连接。
            ExecState state = new ExecState(watch, stdin, closed, session, target.tenantId(),
                    request.clusterId(), request.namespace());
            states.put(id, state);
            if (!session.isOpen()) {
                cleanup(id);
                return;
            }
            // 初始尺寸同步失败时也要按建连失败回收 watch。
            state.resize(request.cols(), request.rows());
            // 调整尺寸期间可能发生断线或撤权。已释放的连接保留失败审计。
            if (state.closed().get()) {
                return;
            }
            // 极短的进程可能在注册回调时就已退出，此时只发退出帧，不再发送 ready。
            watch.exitCode().whenComplete((code, error) -> finish(state, terminal, download, code, error));
            if (terminal != null) {
                notifyReady(state);
            }
            row.setResult("SUCCESS");
            log.info("Pod 终端已打开 session={} user={} route={} tenant={} cluster={} ns={} pod={} container={} action={}",
                    id, row.getActorUsername(), route, target.tenantId(), request.clusterId(), request.namespace(),
                    request.pod(), request.container(), file == null ? "exec" : "download");
        } catch (CloudPlatformException e) {
            row.setResult("DENIED");
            log.warn("Pod exec 拒绝 session={} code={}，异常类型={}", id, e.getCode(), e.getClass().getSimpleName());
            // 只使用平台预定义的提示，不将下游附带的异常详情透传到浏览器。
            String message = EnumResponseType.getMsgByCode(e.getCode());
            fail(session, message == null ? "边界校验失败" : message, CloseStatus.POLICY_VIOLATION);
        } catch (Exception e) {
            log.error("Pod exec 建立失败 session={}", id, FailureDiagnostics.diagnostic(e));
            fail(session, "终端连接建立失败，请稍后重试", CloseStatus.SERVER_ERROR);
        }
    }

    /** 核对必填字段并记录审计目标。空的下载参数仍按下载请求处理。 */
    private ExecRequest readRequest(WebSocketSession session, PlatformAuditLog row) {
        Map<String, String> params = queryParams(session.getUri());
        for (String key : List.of("clusterId", "namespace", "name")) {
            if (!StringUtils.hasText(params.get(key))) {
                row.setResult("DENIED");
                fail(session, "缺少参数: " + key, CloseStatus.POLICY_VIOLATION);
                return null;
            }
        }
        row.setTargetName(params.get("name"));
        row.setClusterId(params.get("clusterId"));
        row.setNamespace(params.get("namespace"));
        if (params.containsKey("download")) {
            row.setAction(AuditAction.TERMINAL_DOWNLOAD);
        }
        return new ExecRequest(params.get("tenantId"), params.get("clusterId"), params.get("namespace"),
                params.get("name"), params.get("container"), parseInt(params.get("cols"), 80),
                parseInt(params.get("rows"), 24), params.get("download"));
    }

    /** 只按握手路由选择凭据，查询参数不能改变访问身份。 */
    private ExecTarget resolveTarget(ExecRequest request, Authentication auth, PodTerminalRoute route) {
        String clusterId = request.clusterId();
        String namespace = request.namespace();
        KubernetesClient client;
        String tenant = null;
        if (route == PodTerminalRoute.CLUSTER) {
            // 管理员身份和命名空间归属都通过后才使用管理端凭据。
            accessResolver.assertClusterAdmin(auth, clusterId);
            // 管理员路由也要核对命名空间归属，传入的租户必须与访问上下文匹配。
            accessResolver.resolveNamespacedAccess(auth, request.tenantId(), clusterId, namespace);
            // 集群终端使用管理端客户端，归属校验的结果不用于切换租户凭据。
            client = clientFactory.getAdminClient(clusterId);
        } else if (route == PodTerminalRoute.TENANT) {
            // 凭据选择、审计和连接期间的分配复查使用同一份已核实的租户身份。
            tenant = accessResolver.requireTenantScope(auth, request.tenantId(), clusterId, namespace);
            AuditTrail.target(tenant, clusterId, namespace);
            // 以核实后的租户选择客户端，后续连接复查沿用同一租户。
            client = clientFactory.getTenantClient(clusterId, tenant);
        } else {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
        ContainerResource container = client.pods().inNamespace(namespace).withName(request.pod())
                .inContainer(request.container());
        return new ExecTarget(container, tenant);
    }

    /** 使用 TTY 启动交互式 Shell，容器缺少 bash 时回退到 sh。 */
    private ExecWatch openTerminal(ContainerResource pod, StdinStream stdin, WsSink terminal) {
        String shellCmd = "if command -v bash >/dev/null 2>&1; then exec bash; else exec sh; fi";
        return pod.readingInput(stdin).writingOutput(terminal).writingError(terminal)
                .withTTY().exec("sh", "-c", shellCmd);
    }

    /** 下载路径作为独立参数传入，关闭 TTY 并隔离标准错误，避免污染文件字节。 */
    private ExecWatch openDownload(ContainerResource pod, String file, FileSink download) {
        return pod.writingOutput(download).writingError(OutputStream.nullOutputStream())
                .exec("sh", "-c", "test -f \"$1\" && exec cat \"$1\"", "download", file);
    }

    /** 与退出帧串行发送，已由退出或断开回调接管的会话不能再次就绪。 */
    private void notifyReady(ExecState state) throws IOException {
        WebSocketSession session = state.session();
        synchronized (session) {
            if (states.get(session.getId()) == state) {
                sendJson(session, Map.of("type", "ready"));
            }
        }
    }

    /** 进程退出时仅由取得连接状态的一方发送尾帧并释放资源，断开后的迟到通知不再写入。 */
    private void finish(ExecState state, WsSink terminal, FileSink download, Integer code, Throwable error) {
        WebSocketSession session = state.session();
        if (!states.remove(session.getId(), state)) {
            return;
        }
        if (error != null) {
            log.warn("Pod exec 退出异常 session={}，异常类型={}", session.getId(), error.getClass().getSimpleName());
        }
        try {
            // 先结束文本解码，再告知前端退出码。下载时由浏览器按源文件字节数核对完整性。
            if (terminal != null) {
                terminal.finish();
            }
            long bytes = download == null ? 0 : download.finish();
            sendJson(session, Map.of("type", "exit", "code", code == null ? -1 : code, "bytes", bytes));
        } catch (Exception e) {
            log.debug("终端退出帧发送失败 session={}，异常类型={}", session.getId(), e.getClass().getSimpleName());
        } finally {
            release(state);
            closeQuietly(session, CloseStatus.NORMAL);
        }
    }

    /** 先回收半途建立的连接。即使发送错误帧失败也结束浏览器连接。 */
    private void fail(WebSocketSession session, String message, CloseStatus status) {
        cleanup(session.getId());
        try {
            sendJson(session, Map.of("type", "error", "message", message));
        } catch (Exception e) {
            log.debug("终端错误帧发送失败 session={}，异常类型={}", session.getId(), e.getClass().getSimpleName());
        } finally {
            closeQuietly(session, status);
        }
    }

    /** 解析终端会话中的文本消息并分派处理。 */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        ExecState state = states.get(session.getId());
        // 文件下载没有标准输入，也不接受交互终端的窗口调整。
        if (state == null || state.stdin() == null || state.closed().get()) {
            return;
        }
        try {
            JsonNode node = jsonMapper.readTree(message.getPayload());
            String type = node.path("type").asString("");
            switch (type) {
                // 写入输入缓冲区，实际发送由 Fabric8 的输入线程完成。
                case "input" -> state.stdin().writeBytes(node.path("data").asString("").getBytes(StandardCharsets.UTF_8));
                case "resize" -> state.resize(node.path("cols").asInt(0), node.path("rows").asInt(0));
                default -> log.debug("忽略未知 exec 消息类型: {}", type);
            }
        } catch (Exception e) {
            // 原始输入可能含敏感文本，不记录帧内容。
            log.warn("终端消息处理失败 session={} type={}", session.getId(), e.getClass().getSimpleName());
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
        log.debug("exec WS 传输错误 session={}，异常类型={}", session.getId(), exception.getClass().getSimpleName());
        cleanup(session.getId());
        closeQuietly(session, CloseStatus.SERVER_ERROR);
    }

    private void cleanup(String sessionId) {
        ExecState state = states.remove(sessionId);
        if (state == null) {
            return;
        }
        release(state);
    }

    /** 状态从映射中移除后再关闭 watch，防止同步触发的退出回调重复回收。 */
    private void release(ExecState state) {
        state.closed().set(true);
        try {
            state.watch().close();
        } catch (Exception e) {
            log.debug("exec 关闭异常 session={}，异常类型={}", state.session().getId(), e.getClass().getSimpleName());
        }
    }

    /** 服务停止时清理终端连接。 */
    @PreDestroy
    public void shutdown() {
        states.values().forEach(state -> terminate(state, CloseStatus.GOING_AWAY));
    }

    /** 服务停止或撤权时只关闭当前连接，避免抢先关闭正在发送退出帧的会话。 */
    private void terminate(ExecState state, CloseStatus status) {
        if (states.remove(state.session().getId(), state)) {
            release(state);
            closeQuietly(state.session(), status);
        }
    }

    /** 清理过期的终端会话。 */
    @Scheduled(fixedDelay = 1000)
    public void closeExpiredSessions() {
        for (ExecState state : states.values()) {
            if (state.tenantId() == null) {
                continue;
            }
            boolean allowed;
            try {
                allowed = accessResolver.mayAccessNamespace(state.tenantId(), state.clusterId(), state.namespace());
            } catch (RuntimeException ex) {
                log.warn("无法确认终端授权，关闭会话 {}", state.session().getId(), FailureDiagnostics.diagnostic(ex));
                allowed = false;
            }
            if (!allowed) {
                terminate(state, CloseStatus.POLICY_VIOLATION);
            }
        }
    }

    // ==================== 消息发送（WebSocketSession 非线程安全，统一加锁） ====================

    /** 交互终端的两路输出共用解码器，跨 write 保留尚未组成完整字符的 UTF-8 尾字节。 */
    private final class WsSink extends OutputStream {
        // 每帧至多 1024 个 UTF-16 单元，为中继的文本帧上限预留 JSON 转义空间。
        private static final int BUFFER_SIZE = 1024;
        private final WebSocketSession session;
        private final AtomicBoolean closed;
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private final ByteBuffer input = ByteBuffer.allocate(BUFFER_SIZE);
        private final CharBuffer text = CharBuffer.allocate(BUFFER_SIZE);
        private boolean finished;

        private WsSink(WebSocketSession session, AtomicBoolean closed) {
            this.session = session;
            this.closed = closed;
        }

        @Override
        public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] data, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, data.length);
            while (length > 0 && !finished && !closed.get()) {
                int size = Math.min(input.remaining(), length);
                input.put(data, offset, size);
                // 普通写入结束时保留不完整的字符，下一次写入从这些字节之后继续。
                decode(false);
                offset += size;
                length -= size;
            }
        }

        /** 进程退出才结束解码，普通 flush 不提前替换半个字符。 */
        private synchronized void finish() throws IOException {
            finished = true;
            decode(true);
        }

        private void decode(boolean end) throws IOException {
            input.flip();
            text.clear();
            // UTF-8 的输出字符单元数不会超过输入字节数，等容量的字符缓冲区可接收本轮全部输出。
            decoder.decode(input, text, end);
            input.compact();
            if (end) {
                decoder.flush(text);
            }
            if (text.position() > 0) {
                sendJson(session, Map.of("type", "output", "data", text.flip().toString()));
            }
        }
    }

    /** 文件内容直接按字节分块，每块单独编码，退出时报告编码前的总字节数。 */
    private final class FileSink extends OutputStream {
        private static final int CHUNK_BYTES = 3072;
        private final WebSocketSession session;
        private final AtomicBoolean closed;
        private long bytes;
        private boolean finished;

        private FileSink(WebSocketSession session, AtomicBoolean closed) {
            this.session = session;
            this.closed = closed;
        }

        @Override
        public void write(int value) throws IOException {
            write(new byte[]{(byte) value}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] data, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, data.length);
            if (closed.get() || finished) {
                return;
            }
            // 统计源端交给输出流的字节，发送失败也不能缩小预期长度，否则前端可能接受截断的文件。
            bytes += length;
            while (length > 0 && !closed.get()) {
                int size = Math.min(length, CHUNK_BYTES);
                byte[] part = Arrays.copyOfRange(data, offset, offset + size);
                sendJson(session, Map.of("type", "file", "data", Base64.getEncoder().encodeToString(part)));
                offset += size;
                length -= size;
            }
        }

        private synchronized long finish() {
            finished = true;
            return bytes;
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
                int required = Math.addExact(len, data.length);
                if (required > buf.length) {
                    buf = Arrays.copyOf(buf, Math.max(required, buf.length << 1));
                }
                System.arraycopy(data, 0, buf, len, data.length);
                len = required;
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

    /** 同一会话串行写帧，发送失败由当前阶段负责关闭连接。 */
    private void sendJson(WebSocketSession session, Map<String, Object> payload) throws IOException {
        synchronized (session) {
            if (!session.isOpen()) {
                throw new IOException("终端连接已关闭");
            }
            session.sendMessage(new TextMessage(jsonMapper.writeValueAsString(payload)));
        }
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (Exception e) {
            log.debug("关闭终端 WebSocket 失败 session={}，异常类型={}", session.getId(), e.getClass().getSimpleName());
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
