package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Elasticsearch（ECK）的用户管理——走 {@code _security} API。
 *
 * <p><b>用户名空间是全局的</b>：平台建的账号统一加 {@code platform_} 前缀，列表再剥掉显示；
 * 只展示 {@code elastic} 与 {@code platform_} 开头的账号。
 *
 * <p><b>走 http 还是 https，只看 CR</b>：{@code spec.http.tls.selfSignedCertificate.disabled=true}
 * 就是明文（与业务指标 exporter 同一条规则，见 {@link ElasticsearchMiddlewareAdapter#tlsEnabled}）。
 *
 * <p>⚠️ 别拿"有没有 TLS Secret"当判据：实例关掉 TLS 后 ECK **照样**生成
 * {@code -es-http-certs-public} 与 {@code -es-http-ca-internal}（真集群实锤 2026-10-27，
 * 拿 Secret 判定会让客户端拿 https 去连明文端口：{@code Unrecognized SSL message}）。
 *
 * <p><b>https 的 CA</b>：{@code <实例名>-es-http-certs-public} 的 {@code ca.crt}，只信这张（**不** trust-all）。
 * 别去 {@code -es-http-ca-internal} 找 {@code ca.crt} —— 那里装的是 CA 自己的密钥对
 * （{@code tls.crt} / {@code tls.key}）。
 */
@Component
public class ElasticsearchUserAdapter implements MiddlewareUserAdapter {

    static final String PLATFORM_PREFIX = "platform_";
    static final String BUILTIN = "elastic";
    static final String ELASTIC_SECRET_SUFFIX = "-es-elastic-user";
    /** 公钥证书：{@code ca.crt} 在这里 */
    static final String CA_SECRET_SUFFIX = "-es-http-certs-public";
    /** CA 的密钥对（只有 tls.crt / tls.key）—— 仅用来判断"实例开了 TLS" */
    static final String CA_KEYPAIR_SUFFIX = "-es-http-ca-internal";
    static final String CA_KEY = "ca.crt";
    static final String SERVICE_SUFFIX = "-es-http";
    static final List<String> ROLES = List.of("只读", "读写", "管理员");

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 返回适用的中间件编码。 */
    @Override
    public String code() {
        return "elasticsearch";
    }

    /**
     * 读取实例内的用户列表。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public List<MiddlewareUserView> list(KubernetesClient client, MiddlewareUserRef ref) {
        // 从平台凭据记录取得角色，账号是否仍存在则以 ES 的查询结果为准。
        Map<String, String> roles = UsersSecret.roles(
                UsersSecret.read(client, ref.namespace(), ref.instanceName()));
        List<MiddlewareUserView> out = new ArrayList<>();
        out.add(view(BUILTIN, "管理员", true, ref));

        String json = call(client, ref, "GET", "/_security/user", null);
        try {
            Iterator<String> names = JSON.readTree(json).fieldNames();
            // 先保留内置管理员，再按 ES 返回顺序补充平台账号及其已记录的角色。
            addPlatformUsers(names, roles, ref, out);
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "解析 Elasticsearch 用户列表失败，请检查服务响应格式", e);
        }
        return out;
    }

    private static void addPlatformUsers(Iterator<String> names, Map<String, String> roles,
                                         MiddlewareUserRef ref, List<MiddlewareUserView> out) {
        while (names.hasNext()) {
            String name = names.next();
            if (!name.startsWith(PLATFORM_PREFIX)) {
                continue;   // elastic 已在最前；其它系统账号不展示
            }
            String display = displayName(name);
            out.add(view(display, roles.getOrDefault(display, ""), false, ref));
        }
    }

    /**
     * 创建实例内的用户。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public String create(KubernetesClient client, MiddlewareUserRef ref, String username, String password, String role) {
        requireRole(role);
        // 用户名先加平台前缀，角色和口令随用户定义一并提交给 ES。
        call(client, ref, "PUT", "/_security/user/" + esUsername(username), userBody(password, role));
        return password;
    }

    /**
     * 移除实例内的用户。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public void drop(KubernetesClient client, MiddlewareUserRef ref, String username) {
        // 使用创建时的前缀定位平台账号，避免将展示名直接当作 ES 内部用户名。
        call(client, ref, "DELETE", "/_security/user/" + esUsername(username), null);
    }

    /**
     * 更新实例用户的口令。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public String changePassword(KubernetesClient client, MiddlewareUserRef ref, String username, String newPassword) {
        String esName = BUILTIN.equals(username) ? BUILTIN : esUsername(username);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("password", newPassword);
        call(client, ref, "POST", "/_security/user/" + esName + "/_password", body);
        if (BUILTIN.equals(username)) {
            writeSecret(client, ref, ref.instanceName() + ELASTIC_SECRET_SUFFIX, BUILTIN, newPassword);
        }
        return newPassword;
    }

    /**
     * 查询可用的用户角色。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public List<String> roles(KubernetesClient client, MiddlewareUserRef ref) {
        return ROLES;
    }

    // ---------- 纯函数 ----------

    static List<String> esRoles(String role) {
        return switch (role == null ? "" : role) {
            case "只读" -> List.of("viewer");
            case "读写" -> List.of("editor");
            case "管理员" -> List.of("superuser");
            // 非法角色不能落回最宽或最窄的默认值：直接拒绝
            default -> throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的角色：" + role + "（可选：" + String.join(" / ", ROLES) + "）");
        };
    }

    static void requireRole(String role) {
        esRoles(role);   // 只做校验
    }

    static Map<String, Object> userBody(String password, String role) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("password", password);
        body.put("roles", esRoles(role));
        return body;
    }

    static String esUsername(String username) {
        return PLATFORM_PREFIX + username;
    }

    static String displayName(String esName) {
        return esName != null && esName.startsWith(PLATFORM_PREFIX)
                ? esName.substring(PLATFORM_PREFIX.length()) : esName;
    }

    static boolean isShown(String esName) {
        return BUILTIN.equals(esName) || (esName != null && esName.startsWith(PLATFORM_PREFIX));
    }

    // ---------- 内部 ----------

    private static MiddlewareUserView view(String username, String role, boolean builtin,
                                           MiddlewareUserRef ref) {
        MiddlewareUserView v = new MiddlewareUserView();
        v.setUsername(username);
        v.setRole(role);
        v.setBuiltin(builtin);
        v.setSecretName(builtin ? ref.instanceName() + ELASTIC_SECRET_SUFFIX
                : UsersSecret.name(ref.instanceName()));
        // 平台侧的 <实例名>-users 用"平台用户名"作 key（不带 ES 的前缀）
        v.setSecretKey(username);
        return v;
    }

    /**
     * 发一次 ES 请求。
     * <p>连接逻辑（Service 名、scheme、CA、凭据）全部在 {@link ElasticsearchRest#call} ——
     * 索引浏览也要用同一套，复制一份只会让两边慢慢分叉。
     */
    private String call(KubernetesClient client, MiddlewareUserRef ref,
                        String method, String path, Object body) {
        return ElasticsearchRest.call(client, ref.namespace(), ref.instanceName(),
                null, method, path, body, TIMEOUT);
    }

    /**
     * 实例自己的 CA（Base64 PEM）：有 TLS 返回 CA，明确没开 TLS 返回 null。
     *
     * <p>开了 TLS 却拿不到 {@code ca.crt} 时直接报错 —— 静默退回 http 只会得到一个没有任何
     * 线索的 {@code null}。
     */
    static String caPem(Secret publicCerts, Secret caKeyPair) {
        String ca = publicCerts == null || publicCerts.getData() == null
                ? null : publicCerts.getData().get(CA_KEY);
        if (ca != null && !ca.isBlank()) {
            return ca;
        }
        if (publicCerts != null || caKeyPair != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该 Elasticsearch 实例开了 HTTP TLS，但找不到 CA 证书：期望 Secret <实例名>"
                            + CA_SECRET_SUFFIX + " 里有 " + CA_KEY
                            + "（ECK 把 CA 公钥放这里，" + CA_KEYPAIR_SUFFIX + " 里只有 tls.crt/tls.key）");
        }
        return null;
    }

    /** 只用实例自己的 CA 建信任链（PEM 里可能有多张证书）。 */
    static SSLContext sslContext(String caPemBase64) throws Exception {
        byte[] pem = Base64.getDecoder().decode(caPemBase64);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int i = 0;
        try (ByteArrayInputStream in = new ByteArrayInputStream(pem)) {
            for (Certificate cert : factory.generateCertificates(in)) {
                store.setCertificateEntry("ca-" + i++, cert);
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        return context;
    }

    private static void writeSecret(KubernetesClient client, MiddlewareUserRef ref,
                                    String secretName, String key, String value) {
        Secret current = client.secrets().inNamespace(ref.namespace()).withName(secretName).get();
        Map<String, String> data = current == null || current.getData() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(current.getData());
        data.put(key, Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        Secret target = current == null
                ? new SecretBuilder().withNewMetadata().withName(secretName).withNamespace(ref.namespace())
                        .endMetadata().withData(data).build()
                : new SecretBuilder(current).withData(data).build();
        client.secrets().inNamespace(ref.namespace()).resource(target).createOrReplace();
    }
}
