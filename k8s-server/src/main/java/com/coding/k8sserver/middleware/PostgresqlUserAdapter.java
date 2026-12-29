package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * PostgreSQL（CNPG）的用户管理——全声明式，一个 JDBC 连接都不用建。
 *
 * <p>用户 = {@code databaseroles.postgresql.cnpg.io} CR（{@code login} + {@code passwordSecret}
 * + {@code inRoles}）；口令存在每用户一个 {@code kubernetes.io/basic-auth} Secret 里，
 * CNPG 负责同步到数据库。显式删除账号时设置回收策略并删除 DatabaseRole，完成后清理凭据。
 *
 * <p>内置账号 = operator 生成的应用账号（Secret {@code <实例名>-app}）。
 */
@Component
public class PostgresqlUserAdapter implements MiddlewareUserAdapter {

    static final String GROUP = "postgresql.cnpg.io";
    static final String VERSION = "v1";
    static final String APP_SECRET_SUFFIX = "-app";
    static final String USER_SECRET_INFIX = "-user-";
    private static final String RELOAD_LABEL = "cnpg.io/reload";
    /** 「管理员」= 数据库 superuser（与 ES / Milvus 的管理员口径一致） */
    static final List<String> ROLES = List.of("只读", "读写", "管理员");

    static final CustomResourceDefinitionContext ROLE_CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup(GROUP).withVersion(VERSION)
            .withPlural("databaseroles").withKind("DatabaseRole").withScope("Namespaced")
            .build();

    /** 返回适用的中间件编码。 */
    @Override
    public String code() {
        return "postgresql";
    }

    /**
     * 读取实例内的用户列表。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public List<MiddlewareUserView> list(KubernetesClient client, MiddlewareUserRef ref) {
        // 从平台 Secret 补充角色说明，实例账号列表由应用账号和匹配的 DatabaseRole 组成。
        Map<String, String> roles = UsersSecret.roles(
                UsersSecret.read(client, ref.namespace(), ref.instanceName()));

        List<MiddlewareUserView> out = new ArrayList<>();
        // 内置应用账号名取自实例配置，展示和防止误删都按实际名称判断。
        String appUser = appUsername(client, ref);
        out.add(view(appUser, "读写", true, ref));

        // 逐个核对角色引用的数据库集群，排除同一命名空间中其他实例的角色。
        for (GenericKubernetesResource cr : client.genericKubernetesResources(ROLE_CRD)
                .inNamespace(ref.namespace()).list().getItems()) {
            Map<String, Object> spec = spec(cr);
            if (!inCluster(spec, ref)) {
                continue;
            }
            String username = String.valueOf(spec.get("name"));
            out.add(view(username, roles.getOrDefault(username, ""), false, ref));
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
        requireRole(role);
        // 内置应用账号名是 operator 生成的（默认 app），不能用它新建
        if (appUsername(client, ref).equals(username)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "内置应用账号不允许重建：" + username);
        }
        String secretName = userSecretName(ref.instanceName(), username);
        // ⚠️ 必须排在写 Secret 之前：重名时先写 Secret 就等于悄悄把别人的口令换掉了
        requireUserAbsent(client, ref, username);
        // 用创建操作写入账号专属凭据，同名 Secret 已存在时不会覆盖。
        client.secrets().inNamespace(ref.namespace())
                .resource(userSecret(secretName, username, password)).create();
        // 将数据库角色关联到当前实例，口令通过刚创建的 Secret 引用。
        client.genericKubernetesResources(ROLE_CRD).inNamespace(ref.namespace())
                .resource(databaseRole(username, ref.instanceName(), secretName, role))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return password;
    }

    /**
     * 「新增用户」必须真的新建：DatabaseRole CR 走 SSA 就是 upsert，重名会把同名角色覆盖掉，
     * 于是「加一个已存在的用户」变成「悄悄改了别人的角色/口令」并返回成功。
     */
    private static void requireUserAbsent(KubernetesClient client, MiddlewareUserRef ref, String username) {
        if (client.genericKubernetesResources(ROLE_CRD).inNamespace(ref.namespace())
                .withName(username).get() != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "用户已存在：" + username);
        }
    }

    private static boolean inCluster(Map<String, Object> spec, MiddlewareUserRef ref) {
        return spec.get("cluster") instanceof Map<?, ?> cluster && ref.instanceName().equals(cluster.get("name"));
    }

    private static GenericKubernetesResource requireRoleOwner(KubernetesClient client, MiddlewareUserRef ref,
                                                               String username) {
        GenericKubernetesResource live = client.genericKubernetesResources(ROLE_CRD).inNamespace(ref.namespace())
                .withName(username).get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "账号不存在：" + username);
        }
        Map<String, Object> spec = spec(live);
        if (!inCluster(spec, ref) || !username.equals(spec.get("name"))
                || !(spec.get("passwordSecret") instanceof Map<?, ?> secret)
                || !userSecretName(ref.instanceName(), username).equals(secret.get("name"))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "账号或凭据不属于当前 PostgreSQL 实例");
        }
        return live;
    }

    private static Secret accountSecret(KubernetesClient client, MiddlewareUserRef ref, String username, String name) {
        Secret secret = client.secrets().inNamespace(ref.namespace()).withName(name).get();
        if (secret != null && (secret.getData() == null || !Base64.getEncoder()
                .encodeToString(username.getBytes(StandardCharsets.UTF_8)).equals(secret.getData().get("username")))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "PostgreSQL 凭据与账号不匹配：" + name);
        }
        return secret;
    }

    /**
     * 移除实例内的用户。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public void drop(KubernetesClient client, MiddlewareUserRef ref, String username) {
        if (appUsername(client, ref).equals(username)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "内置应用账号不允许删除：" + username);
        }
        // 核对角色所属集群、账号名和口令引用，再决定能否修改回收策略。
        GenericKubernetesResource live = requireRoleOwner(client, ref, username);
        String secretName = userSecretName(ref.instanceName(), username);
        // 如果凭据仍存在，还须校验其中的账号名称，避免误删同名 Secret。
        Secret secret = accountSecret(client, ref, username, secretName);
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> roles =
                client.genericKubernetesResources(ROLE_CRD).inNamespace(ref.namespace());
        // CNPG 默认 retain。仅在明确删除账号时修改，保留普通 CR 清理时的默认行为。
        if (!"delete".equals(spec(live).get("databaseRoleReclaimPolicy"))) {
            if (live.getMetadata().getDeletionTimestamp() != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "角色正在按保留策略删除，请检查数据库账号 " + username);
            }
            spec(live).put("databaseRoleReclaimPolicy", "delete");
            live = roles.resource(live).lockResourceVersion().update();
            if (!"delete".equals(spec(live).get("databaseRoleReclaimPolicy"))) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "数据库角色删除策略未生效，已保留账号 " + username);
            }
        }
        if (live.getMetadata().getDeletionTimestamp() == null) {
            roles.resource(live).lockResourceVersion().delete();
        }
        // 等待原角色消失后再删凭据，同名角色已重建或等待超时时保留凭据。
        awaitRoleDeletion(client, ref, username, live.getMetadata().getUid());
        if (secret != null) {
            client.secrets().inNamespace(ref.namespace()).resource(secret).lockResourceVersion().delete();
        }
    }

    // DELETE 可先返回 202，等待 CNPG 完成回收。用 get 确认，无需额外授予 watch。
    private static void awaitRoleDeletion(KubernetesClient client, MiddlewareUserRef ref, String username, String uid) {
        Resource<GenericKubernetesResource> role =
                client.genericKubernetesResources(ROLE_CRD).inNamespace(ref.namespace()).withName(username);
        for (int attempt = 0; attempt <= 20; attempt++) {
            GenericKubernetesResource remaining = role.get();
            if (remaining == null) {
                return;
            }
            if (!Objects.equals(uid, remaining.getMetadata().getUid())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "同名角色已重建，已停止清理凭据");
            }
            if (attempt == 20) {
                break;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
                Thread.currentThread().interrupt();
                throw new CloudPlatformException(EnumResponseType.ERROR, "等待账号删除时中断，已保留凭据");
            }
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "等待 PostgreSQL 删除账号 " + username + " 超时，已保留凭据，请检查 DatabaseRole 状态");
    }

    /**
     * 更新实例用户的口令。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public String changePassword(KubernetesClient client, MiddlewareUserRef ref, String username, String newPassword) {
        boolean builtin = appUsername(client, ref).equals(username);
        if (!builtin) {
            requireRoleOwner(client, ref, username);
        }
        String secretName = builtin ? ref.instanceName() + APP_SECRET_SUFFIX : userSecretName(ref.instanceName(), username);
        Secret current = accountSecret(client, ref, username, secretName);
        if (current == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "找不到凭据 Secret：" + secretName);
        }
        SecretBuilder updated = new SecretBuilder(current)
                .addToData("password", Base64.getEncoder().encodeToString(newPassword.getBytes(StandardCharsets.UTF_8)));
        // 旧版创建的账号缺少重载标签。与口令一起更新，让 CNPG 立即收到同一版本的变更。
        // 内置应用账号的 Secret 由 CNPG 自己管理。
        if (!builtin) {
            updated.editMetadata().addToLabels(RELOAD_LABEL, "true").endMetadata();
        }
        client.secrets().inNamespace(ref.namespace())
                .resource(updated.build()).lockResourceVersion().update();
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

    // ---------- 纯函数（单测直接断言） ----------

    static GenericKubernetesResource databaseRole(String username, String cluster, String secretName, String role) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("name", username);
        spec.put("cluster", Map.of("name", cluster));
        spec.put("login", true);
        spec.put("ensure", "present");
        spec.put("passwordSecret", Map.of("name", secretName));
        if ("管理员".equals(role)) {
            spec.put("superuser", true);
        } else {
            spec.put("inRoles", "只读".equals(role)
                    ? List.of("pg_read_all_data")
                    : List.of("pg_read_all_data", "pg_write_all_data"));
        }
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setApiVersion(GROUP + "/" + VERSION);
        cr.setKind("DatabaseRole");
        ObjectMeta meta = new ObjectMeta();
        meta.setName(username);
        cr.setMetadata(meta);
        cr.setAdditionalProperties(Map.of("spec", spec));
        return cr;
    }

    static Secret userSecret(String secretName, String username, String password) {
        return new SecretBuilder()
                .withNewMetadata().withName(secretName).addToLabels(RELOAD_LABEL, "true").endMetadata()
                .withType("kubernetes.io/basic-auth")
                .addToStringData("username", username)
                .addToStringData("password", password)
                .build();
    }

    static void requireRole(String role) {
        if (!ROLES.contains(role)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的角色：" + role + "（可选：" + String.join(" / ", ROLES) + "）");
        }
    }

    static String userSecretName(String instanceName, String username) {
        return instanceName + USER_SECRET_INFIX + username;
    }

    // ---------- 内部 ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(GenericKubernetesResource cr) {
        Object spec = cr.getAdditionalProperties() == null ? null : cr.getAdditionalProperties().get("spec");
        return spec instanceof Map ? (Map<String, Object>) spec : Map.of();
    }

    /** operator 生成的应用账号名（Secret {@code <实例名>-app} 的 username 键） */
    private static String appUsername(KubernetesClient client, MiddlewareUserRef ref) {
        Secret secret = client.secrets().inNamespace(ref.namespace())
                .withName(ref.instanceName() + APP_SECRET_SUFFIX).get();
        String encoded = secret == null || secret.getData() == null ? null : secret.getData().get("username");
        if (encoded == null || encoded.isBlank()) {
            return "app";
        }
        return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    private static MiddlewareUserView view(String username, String role, boolean builtin,
                                           MiddlewareUserRef ref) {
        MiddlewareUserView v = new MiddlewareUserView();
        v.setUsername(username);
        v.setRole(role);
        v.setBuiltin(builtin);
        v.setSecretName(builtin ? ref.instanceName() + APP_SECRET_SUFFIX
                : userSecretName(ref.instanceName(), username));
        v.setSecretKey("password");
        return v;
    }
}
