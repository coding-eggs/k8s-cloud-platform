package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Milvus 用户管理（RESTful v2）。
 *
 * <p>改 root 口令沿用 {@link MilvusPasswordClient#update}（详情页的"改密码"也走那条）；
 * 本类补上列表 / 新增 / 删除 / 角色查询。
 *
 * <p><b>认证</b>：开了鉴权的实例，v2 REST 要带 {@code Authorization: Basic base64(root:口令)}
 * （**不是 Bearer** —— Milvus 会按 Base64 解码 Basic 的凭据，而 Bearer 期望明文
 * {@code root:口令}；平台手里是 Base64，所以只能走 Basic。见 {@link MilvusRest}）；
 * 凭据从 {@code <实例名>-milvus-auth} 读（拿不到 = 没开鉴权，不带认证头）。
 *
 * <p>角色：实测实例 {@code roles/list} 只有 {@code admin} / {@code public}，而 {@code public}
 * 默认没有任何权限 —— 所以下拉里只给 {@code admin}，将来实例里出现别的角色会自动出现。
 */
@Component
public class MilvusUserAdapter implements MiddlewareUserAdapter {

    static final String BUILTIN = "root";
    static final String AUTH_SECRET_SUFFIX = "-milvus-auth";
    static final String USERS_PATH = "/v2/vectordb/users/list";
    static final String CREATE_PATH = "/v2/vectordb/users/create";
    static final String DROP_PATH = "/v2/vectordb/users/drop";
    static final String ROLES_PATH = "/v2/vectordb/roles/list";
    static final String GRANT_PATH = "/v2/vectordb/roles/grant_role";

    /** 返回适用的中间件编码。 */
    @Override
    public String code() {
        return "milvus";
    }

    /**
     * 读取实例内的用户列表。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public List<MiddlewareUserView> list(KubernetesClient client, MiddlewareUserRef ref) {
        // 从同一份 Secret 读取平台管理的账号和角色，供后续筛选实例返回的用户。
        Secret usersSecret = UsersSecret.read(client, ref.namespace(), ref.instanceName());
        Map<String, String> platformUsers = UsersSecret.passwords(usersSecret);
        Map<String, String> roles = UsersSecret.roles(usersSecret);

        // 以实例实际返回的用户名为准，内置管理员单列，其余只展示平台已登记的账号。
        List<String> names = parseNames(MilvusRest.post(baseUrl(ref.instanceName(), ref.namespace()),
                USERS_PATH, Map.of(), credential(client, ref)).toString());

        List<MiddlewareUserView> out = new ArrayList<>();
        out.add(view(BUILTIN, "admin", true, ref));
        for (String name : names) {
            if (BUILTIN.equals(name) || !platformUsers.containsKey(name)) {
                continue;   // 别人手工建的账号不接管
            }
            out.add(view(name, roles.getOrDefault(name, ""), false, ref));
        }
        return out;
    }

    /**
     * 创建实例内的用户。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public String create(KubernetesClient client, MiddlewareUserRef ref, String username, String password, String role) {
        String base = baseUrl(ref.instanceName(), ref.namespace());
        // 创建前实时查询本实例可分配的角色，失效的选项不能直接用于授权。
        List<String> roles = rolesFrom(client, ref);
        if (!roles.contains(role)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "角色 " + role + " 在该实例上不可用（实测可选：" + String.join(" / ", roles) + "）");
        }
        // 使用实例管理凭据调用创建接口，此时尚未给新账号分配角色。
        MilvusRest.post(base, CREATE_PATH, createBody(username, password), credential(client, ref));
        // 账号创建和角色授予是两次请求，授权失败时这里不会撤销已经创建的账号。
        MilvusRest.post(base, GRANT_PATH, grantBody(role, username), credential(client, ref));
        return password;
    }

    /**
     * 移除实例内的用户。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public void drop(KubernetesClient client, MiddlewareUserRef ref, String username) {
        // 从实例名和命名空间确定服务地址，用该实例的管理凭据执行删除。
        MilvusRest.post(baseUrl(ref.instanceName(), ref.namespace()), DROP_PATH,
                Map.of("userName", username), credential(client, ref));
    }

    /**
     * 更新实例用户的口令。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public String changePassword(KubernetesClient client, MiddlewareUserRef ref, String username, String newPassword) {
        // 内置管理员从鉴权 Secret 取旧口令，普通账号从实例的用户记录中取。
        String old = BUILTIN.equals(username)
                ? builtinPassword(client, ref)
                : UsersSecret.passwords(UsersSecret.read(client, ref.namespace(), ref.instanceName()))
                        .get(username);
        if (old == null || old.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "找不到账号 " + username + " 的当前口令");
        }
        // Milvus 改密需要同时提交当前口令和新口令，成功后才同步平台凭据。
        MilvusPasswordClient.update(baseUrl(ref.instanceName(), ref.namespace()), username, old, newPassword);
        if (BUILTIN.equals(username)) {
            // 内置账号的"事实来源"是 <实例名>-milvus-auth：不写回，下一次改口令取到的旧口令就是错的
            writePassword(client, ref, ref.instanceName() + AUTH_SECRET_SUFFIX, newPassword);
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
        // Milvus 的角色是实例里现查的（实测只有 admin / public，public 无权限不给选）
        return rolesFrom(client, ref);
    }

    List<String> rolesFrom(KubernetesClient client, MiddlewareUserRef ref) {
        // 从当前实例返回的角色名中排除 public，查询选项和创建校验共用这一结果。
        return assignableRoles(parseNames(MilvusRest.post(baseUrl(ref.instanceName(), ref.namespace()),
                ROLES_PATH, Map.of(), credential(client, ref)).toString()));
    }

    // ---------- 纯函数 ----------

    /** {@code public} 默认无权限，不给选。 */
    static List<String> assignableRoles(List<String> all) {
        return all.stream().filter(r -> !"public".equals(r)).toList();
    }

    static Map<String, Object> createBody(String username, String password) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userName", username);
        body.put("password", password);
        return body;
    }

    static Map<String, Object> grantBody(String role, String username) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roleName", role);
        body.put("userName", username);
        return body;
    }

    static String baseUrl(String instanceName, String namespace) {
        return "http://" + instanceName + "-milvus." + namespace + ".svc:19530";
    }

    /** RESTful v2 的响应：{@code {"code":0,"data":["root","alice"]}} —— 取 data 数组 */
    static List<String> parseNames(String responseJson) {
        List<String> out = new ArrayList<>();
        try {
            JsonNode data = new ObjectMapper()
                    .readTree(responseJson).path("data");
            if (data.isArray()) {
                data.forEach(n -> out.add(n.asText()));
            }
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "解析 Milvus 列表失败，请检查服务响应格式", e);
        }
        return out;
    }

    // ---------- 内部 ----------

    /** {@code Base64("root:口令")}，作为 {@code Authorization: Basic} 凭据；实例没开鉴权时返回 null（REST 不需要认证）。 */
    private static String credential(KubernetesClient client, MiddlewareUserRef ref) {
        Secret secret = client.secrets().inNamespace(ref.namespace())
                .withName(ref.instanceName() + AUTH_SECRET_SUFFIX).get();
        if (secret == null || secret.getData() == null) {
            return null;
        }
        String user = decode(secret.getData().get("username"));
        String password = decode(secret.getData().get("password"));
        if (password == null || password.isBlank()) {
            return null;
        }
        return Base64.getEncoder().encodeToString(
                ((user == null || user.isBlank() ? BUILTIN : user) + ":" + password)
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static String builtinPassword(KubernetesClient client, MiddlewareUserRef ref) {
        Secret secret = client.secrets().inNamespace(ref.namespace())
                .withName(ref.instanceName() + AUTH_SECRET_SUFFIX).get();
        String encoded = secret == null || secret.getData() == null ? null : secret.getData().get("password");
        if (encoded == null || encoded.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "实例没有开启鉴权（找不到 Secret " + ref.instanceName() + AUTH_SECRET_SUFFIX + "）");
        }
        return decode(encoded);
    }

    private static void writePassword(KubernetesClient client, MiddlewareUserRef ref,
                                      String secretName, String password) {
        Secret current = client.secrets().inNamespace(ref.namespace()).withName(secretName).get();
        if (current == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "找不到凭据 Secret：" + secretName);
        }
        Map<String, String> data = current.getData() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(current.getData());
        data.put("password", Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
        client.secrets().inNamespace(ref.namespace())
                .resource(new SecretBuilder(current).withData(data).build()).createOrReplace();
    }

    private static String decode(String base64) {
        return base64 == null ? null : new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    private static MiddlewareUserView view(String username, String role, boolean builtin,
                                           MiddlewareUserRef ref) {
        MiddlewareUserView v = new MiddlewareUserView();
        v.setUsername(username);
        v.setRole(role);
        v.setBuiltin(builtin);
        v.setSecretName(builtin ? ref.instanceName() + AUTH_SECRET_SUFFIX : UsersSecret.name(ref.instanceName()));
        v.setSecretKey(username);
        return v;
    }
}
