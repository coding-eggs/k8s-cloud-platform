package com.coding.platformapi.k8s;

import com.coding.common.audit.AuditHeaders;
import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.system.ResponseData;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.TypeFactory;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * k8s-server HTTP 内核（{@link K8sClient} / Calico、节点、Pod、生命周期各专用 client 共用底座）：
 * <ul>
 *   <li>认证：透传当前请求的管理员 token（Authorization 头原样转发）</li>
 *   <li>错误：k8s-server 返回 code≠200 时原样转 CloudPlatformException（共用 EnumResponseType）；
 *       空 body = 请求没走到业务层（如安全链默认 401 entry point）</li>
 * </ul>
 */
@Slf4j
@Component
public class K8sServerGateway {

    private final RestClient restClient;
    private final RestClient monitorClient;

    /**流式透传专用（Pod 日志 follow）：读超时放宽，避免安静容器 >120s 无输出时被掐断 */
    private final RestClient streamRestClient;

    /**
     * api↔k8s-server 内部通信专用 mapper（反序列化 k8s-server 响应用），与共享 {@code JsonMapperConfig} 解耦。
     */
    private final JsonMapper jsonMapper;

    /**
     * 只对执行面响应使用三参数构造。无参构造会补上成功码，导致缺少 code 的代理响应被当成成功。
     */
    private abstract static class ResponseDataMixin {
        @JsonCreator
        ResponseDataMixin(@JsonProperty("code") Integer code, @JsonProperty("msg") String msg,
                          @JsonProperty("data") Object data) {
        }
    }

    /** 初始化执行面请求使用的客户端和响应解析配置。 */
    public K8sServerGateway(@Value("${k8s.server.url:http://127.0.0.1:8080}") String baseUrl) {
        SimpleClientHttpRequestFactory factory =
                new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        //开通/清理可能跨多个集群，读超时放宽（资源 CRUD 常规秒级）
        factory.setReadTimeout(120_000);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
        SimpleClientHttpRequestFactory monitorFactory = new SimpleClientHttpRequestFactory();
        monitorFactory.setConnectTimeout(2_000);
        monitorFactory.setReadTimeout(4_000);
        this.monitorClient = RestClient.builder().baseUrl(baseUrl).requestFactory(monitorFactory).build();

        //流式专用：连接超时同常规；读超时放宽到 30 分钟（= 每 30 分钟内只要有日志输出即续命），
        //与 k8s-server 侧异步超时长一致，避免安静容器在 120s 无输出时被本层掐断。
        SimpleClientHttpRequestFactory streamFactory = new SimpleClientHttpRequestFactory();
        streamFactory.setConnectTimeout(10_000);
        streamFactory.setReadTimeout(30 * 60 * 1000);
        this.streamRestClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(streamFactory)
                .build();

        //专用 mapper：只做标准反序列化，null 保持 null。刻意不套用共享配置的 null 值改写
        //（对象→{}、数组→[]、字符串/数字→""、布尔→false），避免 k8s-server 的空对象字段被读成"非空的空对象"。
        //保留 ACCEPT_EMPTY_STRING_AS_NULL_OBJECT：k8s-server 把 null 数字序列化成 ""，需容忍并还原为 null。
        this.jsonMapper = JsonMapper.builder()
                .addMixIn(ResponseData.class, ResponseDataMixin.class)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .configure(DeserializationFeature.ACCEPT_EMPTY_STRING_AS_NULL_OBJECT, true)
                .build();
    }

    /**ResponseData&lt;T&gt; 类型（T 为运行时类，供类型化反序列化） */
    public JavaType responseType(Class<?> dataClass) {
        return jsonMapper.getTypeFactory().constructParametricType(ResponseData.class, dataClass);
    }

    /**ResponseData&lt;List&lt;T&gt;&gt; 类型 */
    public JavaType listResponseType(Class<?> itemClass) {
        return jsonMapper.getTypeFactory().constructParametricType(ResponseData.class,
                jsonMapper.getTypeFactory().constructCollectionType(List.class, itemClass));
    }

    /**ResponseData&lt;Map&lt;String, List&lt;String&gt;&gt;&gt; 类型（集群 API 能力：group→versions） */
    public JavaType capabilityResponseType() {
        TypeFactory tf = jsonMapper.getTypeFactory();
        JavaType mapType = tf.constructMapType(Map.class,
                tf.constructType(String.class),
                tf.constructCollectionType(List.class, String.class));
        return tf.constructParametricType(ResponseData.class, mapType);
    }

    /**
     * 调 k8s-server（任意动词）：透传 Authorization，code≠200 原样转 CloudPlatformException。
     * respType 为 ResponseData&lt;T&gt; 完整类型；返回 data。
     *
     * <p><b>流式（2026-10-10 方案 A）</b>：响应体从 {@code InputStream} 直接反序列化，<b>不再</b>先读成 String
     * —— 旧实现的峰值是「byte[] + String(≈2×) + 对象图」，大响应（跨命名空间列举）上就是几百 MB。
     * 读取时只累计字节数，用于区分空响应和解析失败。响应正文可能含凭据。
     */
    public <T> T exchange(HttpMethod method, String path, Map<String, String> params, Object body, JavaType respType) {
        return exchangeWith(restClient, method, path, params, body, respType);
    }

    /** Fast partial-result path for monitor target discovery. */
    <T> T monitor(String path, Object body, JavaType respType) {
        return exchangeWith(monitorClient, HttpMethod.POST, path, null, body, respType);
    }

    /**
     * 慢速通道（30 分钟读超时）：给 helm 安装这类分钟级长任务用。
     * 常规 {@link #exchange} 的读超时是 120s，装一个栈会被提前掐断。
     */
    public <T> T exchangeSlow(HttpMethod method, String path, Map<String, String> params, Object body, JavaType respType) {
        return exchangeWith(streamRestClient, method, path, params, body, respType);
    }

    /** 只有实例创建、调整和删除依赖写入回执决定后续台账或清理动作。 */
    private static boolean middlewareWrite(String path) {
        return path.startsWith("/middleware/") && (path.endsWith("/instances")
                || path.endsWith("/instances/scale") || path.endsWith("/instances/delete"));
    }

    /** 向执行面发送请求并按调用方声明的类型读取响应。 */
    private <T> T exchangeWith(RestClient client, HttpMethod method, String path, Map<String, String> params,
                               Object body, JavaType respType) {
        String uri = buildUri(path, params);
        try {
            RestClient.RequestBodySpec spec = client.method(method)
                    .uri(uri)
                    .headers(this::passThroughAuthorization);
            if (body != null) {
                spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
            }
            //不用 retrieve()：401/403 也带 ResponseData JSON，统一按 body.code 判定
            return spec.exchange((request, response) -> readResponse(path, response, respType));
        } catch (CloudPlatformException e) {
            throw e;
        } catch (Exception e) {
            if (path.startsWith("/secrets")) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "Secret 接口调用失败");
            }
            if (K8sComponentClient.ISTIO_HTTPS_PATH.equals(path)) {
                // 序列化或上游异常可能包含 PEM，禁止将异常详情转给日志和操作记录。
                throw new CloudPlatformException(EnumResponseType.ERROR, "调用 Istio HTTPS 证书接口失败");
            }
            if (middlewareWrite(path)) {
                // 传输中断可能发生在集群写入后，不能把它当成业务拒绝，也不打印请求内容。
                log.error("中间件执行面未返回回执，异常类型 {}", e.getClass().getSimpleName());
                throw new MiddlewareResultUnknownException();
            }
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "调用 k8s-server 失败，请检查执行面服务状态", e);
        }
    }

    /**
     * 带**请求体流**的 POST：请求体不缓冲（浏览器上传走这条），Content-Length 由调用方给出。
     *
     * <p>为什么不用 JSON / multipart：上传的大头就是文件本身，multipart 会在两端各解析一次；
     * 这里直接把输入流接到 HTTP 输出流，配合 {@code size} 参数让下游知道长度（MinIO 的 putObject 需要）。
     */
    public <T> T exchangeStreamBody(String path, Map<String, String> params,
                                    InputStream in, long contentLength, JavaType respType) {
        String uri = buildUri(path, params);
        try {
            return streamRestClient.method(HttpMethod.POST)
                    .uri(uri)
                    .headers(this::passThroughAuthorization)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(new SizedInputStreamResource(in, contentLength))
                    .exchange((request, response) -> readResponse(path, response, respType));
        } catch (CloudPlatformException e) {
            throw e;
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "调用 k8s-server 失败，请核对文件上传结果", e);
        }
    }

    /** 解析 ResponseData 信封：code≠200 抛 CloudPlatformException，成功返回 data */
    private static void captureExecution(HttpHeaders headers) {
        AuditTrail.acceptTarget(headers.getFirst(AuditHeaders.TARGET));
        AuditTrail.identity(headers.getFirst(AuditHeaders.IDENTITY));
    }

    /** 先记录上游执行信息，再按响应状态和目标类型解析内容。 */
    private <T> T readResponse(String path, ClientHttpResponse response,
                               JavaType respType) throws IOException {
        captureExecution(response.getHeaders());
        int status = response.getStatusCode().value();
        CountingResponseStream in = new CountingResponseStream(response.getBody());
        ResponseData<T> resp;
        try {
            resp = jsonMapper.readValue(in, respType);
        } catch (Exception e) {
            if (status == 401) {
                throw new K8sServerUnauthorizedException(EnumResponseType.USER_UN_LOGIN.getCode(),
                        "k8s-server 拒绝了凭据 (HTTP 401)");
            }
            if (middlewareWrite(path)) {
                log.error("中间件操作响应无法解析，HTTP {}，异常类型 {}", status, e.getClass().getSimpleName());
                throw new MiddlewareResultUnknownException();
            }
            if (in.totalBytes() == 0) {
                log.error("k8s-server 返回空响应，HTTP {}", status);
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "k8s-server 返回空响应 (HTTP " + status + ")");
            }
            if (path.startsWith("/secrets")) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "Secret 接口响应解析失败");
            }
            if (K8sComponentClient.ISTIO_HTTPS_PATH.equals(path)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "Istio HTTPS 证书接口响应解析失败");
            }
            log.error("解析 k8s-server 响应失败，HTTP {}，已读取 {} 字节",
                    status, in.totalBytes(), FailureDiagnostics.diagnostic(e));
            throw new CloudPlatformException(EnumResponseType.ERROR, "k8s-server 响应解析失败");
        }
        // 代理错误或无业务码的响应不能证明集群未执行写入。
        Integer code = resp == null ? null : resp.getCode();
        if (middlewareWrite(path) && status != 401 && (status >= 500 || code == null)) {
            throw new MiddlewareResultUnknownException();
        }
        if (!EnumResponseType.SUCCESS.getCode().equals(code)) {
            String msg = "k8s-server 调用失败（HTTP " + status + "）";
            if (K8sComponentClient.ISTIO_HTTPS_PATH.equals(path)) {
                msg = "Istio HTTPS 证书检查或导入失败";
            } else if (code != null && resp.getMsg() != null) {
                msg = resp.getMsg();
            }
            if (code == null) {
                code = EnumResponseType.ERROR.getCode();
            }
            if (status == 401) {
                throw new K8sServerUnauthorizedException(code, msg);
            }
            throw new CloudPlatformException(code, msg);
        }
        return resp.getData();
    }

    /** 已知长度的输入流：告诉 HTTP 客户端 Content-Length（InputStreamResource 默认会把流读一遍来数长度） */
    private static final class SizedInputStreamResource extends InputStreamResource {
        private final long length;

        private SizedInputStreamResource(InputStream in, long length) {
            super(in);
            this.length = length;
        }

        /** 使用已知长度，避免为了计算长度再次消费输入流。 */
        @Override
        public long contentLength() {
            return length;
        }
    }

    /**
     * 流式 GET：响应体原样透传到 out（Pod 日志场景，不整体缓冲）。
     * k8s-server 成功 = text/plain；失败 = ResponseData JSON → 解析后抛 CloudPlatformException。
     */
    public void streamGet(String path, Map<String, String> params, OutputStream out) {
        String uri = buildUri(path, params);
        try {
            streamRestClient.method(HttpMethod.GET)
                    .uri(uri)
                    .headers(this::passThroughAuthorization)
                    .exchange((request, response) -> {
                        captureExecution(response.getHeaders());
                        int status = response.getStatusCode().value();
                        MediaType contentType = response.getHeaders().getContentType();
                        boolean json = contentType != null && contentType.isCompatibleWith(MediaType.APPLICATION_JSON);
                        // | json)|流式接口收到 HTTP 200 也要检查内容类型。JSON 按错误响应解析，不能写进下载流。
                        if (status != 200 || json) {
                            String body = StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
                            ErrorInfo err = parseError(body, status);
                            throw new CloudPlatformException(err.code(), err.msg());
                        }
                        response.getBody().transferTo(out);
                        out.flush();
                        return null;
                    });
        } catch (CloudPlatformException e) {
            throw e;
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "调用 k8s-server 失败，流式传输未完成", e);
        }
    }

    private String buildUri(String path, Map<String, String> params) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath(path);
        if (params != null) {
            params.forEach(builder::queryParam);
        }
        return builder.build().toUriString();
    }

    /** 流式请求也按执行面响应格式解析错误，只有业务码和提示完整时才转发文案。 */
    private ErrorInfo parseError(String body, int status) {
        ErrorInfo fallback = new ErrorInfo(EnumResponseType.ERROR.getCode(), "k8s-server 流式接口返回 HTTP " + status);
        if (body == null || body.isBlank()) {
            return fallback;
        }
        try {
            // 只读取业务码和提示，忽略代理返回的其他内容。
            ResponseData<Void> error = jsonMapper.readValue(body, responseType(Void.class));
            if (error == null || error.getCode() == null || error.getMsg() == null || error.getMsg().isBlank()) {
                return fallback;
            }
            return new ErrorInfo(error.getCode(), error.getMsg());
        } catch (JacksonException invalid) {
            // 非 JSON 或类型错误时保留 HTTP 状态，解析异常可能包含原始响应。
            return fallback;
        }
    }

    /**
     * 后台任务（虚拟线程）委托的 Authorization。
     *
     * <p>worker 线程里没有请求上下文 —— 组件安装这类分钟级任务只能异步执行，但调用 k8s-server
     * 仍需要发起人的凭据。复制的是**字符串**，不是 request 对象：响应返回后容器会回收 request，
     * 晚读会读到别人的头或直接抛异常。
     */
    private static final ThreadLocal<String> DELEGATED_AUTHORIZATION = new ThreadLocal<>();

    /**
     * 在委托凭据下执行一段后台工作（作用域仅限 body，异常也会清理）。
     * 典型用法：`executor.submit(() -> runAs(auth, () -> run(...)))`。
     */
    public static void runAs(String authorization, Runnable body) {
        // 嵌套调用时保存外层凭据，退出时恢复。最外层退出后移除线程变量。
        String previous = DELEGATED_AUTHORIZATION.get();
        DELEGATED_AUTHORIZATION.set(authorization);
        // 委托身份仅在本次调用内生效，结束后恢复进入前的线程上下文。
        try {
            body.run();
        } finally {
            if (previous == null) {
                DELEGATED_AUTHORIZATION.remove();
            } else {
                DELEGATED_AUTHORIZATION.set(previous);
            }
        }
    }

    /** 当前线程生效的委托凭据（正常请求线程为 null） */
    public static String delegatedAuthorization() {
        return DELEGATED_AUTHORIZATION.get();
    }

    /** 当前请求的 Authorization；不在请求线程上时为 null */
    public static String currentAuthorization() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            return servletAttrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        }
        return null;
    }

    /** 嵌套的异步操作沿用调用方当前生效的委托身份。 */
    public static String effectiveAuthorization() {
        String delegated = delegatedAuthorization();
        return delegated != null ? delegated : currentAuthorization();
    }

    private void passThroughAuthorization(HttpHeaders headers) {
        if (AuditTrail.requestId() != null) {
            headers.set(AuditHeaders.REQUEST,AuditTrail.requestId());
        }
        if (AuditTrail.executionId() != null) {
            headers.set(AuditHeaders.EXECUTION,AuditTrail.executionId());
        }
        String authorization = effectiveAuthorization();
        if (authorization != null) {
            headers.set(HttpHeaders.AUTHORIZATION, authorization);
        } else {
            log.warn("无请求上下文，调用 k8s-server 未携带 Authorization（后台任务场景需改用服务身份）");
        }
    }

    /**
     * code + msg
     *
     * @param code 错误码
     * @param msg 错误说明
     */
    private record ErrorInfo(int code, String msg) {
    }

    /** 保留流式读取及空响应判断，不缓存上游正文。 */
    private static final class CountingResponseStream extends FilterInputStream {

        private long total;

        private CountingResponseStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                total++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) {
                total += count;
            }
            return count;
        }

        private long totalBytes() {
            return total;
        }
    }
}
