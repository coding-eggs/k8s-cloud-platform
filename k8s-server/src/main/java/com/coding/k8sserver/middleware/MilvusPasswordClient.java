package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 调 Milvus 的 RESTful v2 改 root 口令。
 *
 * <p><b>为什么必须调 API</b>：Milvus 只在**首次初始化元数据**时用 {@code defaultRootPassword} 建 root
 * （{@code MetaTable.InitCredential} 查到 root 已存在就直接返回）。之后改 CR、改 Secret、重启 Pod
 * 都不会改密码 —— 只能走 {@code update_password}。
 *
 * <p><b>地址</b>用集群内 Service DNS（{@code <实例名>-milvus.<ns>.svc:19530}）：与
 * {@code SeaweedS3Service} 同一前提 —— k8s-server 能连到目标集群的业务网段。平台主集群满足；
 * 跨集群连接失败时仅提示核对口令状态，避免在错误中泄露目标地址。
 */
final class MilvusPasswordClient {

    static final String PATH = "/v2/vectordb/users/update_password";

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private MilvusPasswordClient() {
    }

    /** 请求体：Milvus RESTful v2 的字段名（userName / password / newPassword）。 */
    static String body(String username, String oldPassword, String newPassword) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("userName", username);
        m.put("password", oldPassword);
        m.put("newPassword", newPassword);
        try {
            return JSON.writeValueAsString(m);
        } catch (Exception e) {
            throw new IllegalStateException("拼 Milvus 改密码请求体失败", e);
        }
    }

    /**
     * HTTP 2xx 且响应 code（若提供）为 0 时视为改密成功。失败时只展示 HTTP 状态和数值错误码。
     *
     * <p><b>必须带 Basic 认证</b>：开鉴权的实例上，不带 {@code Authorization} 会直接
     * 401 {@code {"code":1800,"message":"user hasn't authenticated"}}（真集群实测），
     * 哪怕请求体里有旧口令也一样。凭据用「用户名 + 当前口令」，也就是 body 里的 {@code password}。
     *
     * @param baseUrl 形如 {@code http://mw-milvus-xxxx-milvus.ns.svc:19530}（不带尾斜杠）
     */
    static void update(String baseUrl, String username, String oldPassword, String newPassword) {
        String credential = Base64.getEncoder().encodeToString(
                ((username == null || username.isBlank() ? "root" : username) + ":" + oldPassword)
                        .getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + PATH))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Basic " + credential)
                .POST(HttpRequest.BodyPublishers.ofString(
                        body(username, oldPassword, newPassword), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
            throw new CloudPlatformException(EnumResponseType.ERROR, "改密码请求被中断");
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "调用 Milvus 接口失败，请核对口令是否已生效", e);
        }
        int code = codeOf(response.body());
        if (response.statusCode() / 100 == 2 && code == 0) {
            return;
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "Milvus 拒绝改密码" + MilvusRest.errorStatus(response.statusCode(), code));
    }

    /** Milvus v2 的响应体是 {@code {"code":0,...}}；解析不出就按成功（2xx 已说明问题不大）。 */
    static int codeOf(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return 0;
        }
        try {
            JsonNode code = JSON.readTree(responseBody).get("code");
            return code == null || code.isNull() ? 0 : code.asInt(0);
        } catch (Exception e) {
            return 0;
        }
    }
}
