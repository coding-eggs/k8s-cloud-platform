package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Kafka（Strimzi）的用户管理：用户 = {@code kafkausers.kafka.strimzi.io} CR（SCRAM-SHA-512）。
 *
 * <p>operator 会为用户生成同名 Secret（含 {@code password}），所以"建用户"之后要等它出现；
 * 改口令 = 删 CR 再建（Strimzi 只在创建时生成 SCRAM 凭据）。
 *
 * <p><b>本批不开授权</b>：所有认证用户全权，角色只有一个 {@code client}。
 */
@Component
public class KafkaUserAdapter implements MiddlewareUserAdapter {

    static final String CLUSTER_LABEL = "strimzi.io/cluster";
    static final List<String> ROLES = List.of("client");

    static final CustomResourceDefinitionContext USER_CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup(KafkaMiddlewareAdapter.KAFKA.getGroup()).withVersion(KafkaMiddlewareAdapter.KAFKA.getVersion())
            .withPlural("kafkausers").withKind("KafkaUser").withScope("Namespaced")
            .build();

    /** 等 operator 生成用户 Secret 的上限（秒） */
    private static final int SECRET_WAIT_SECONDS = 10;

    /** 返回适用的中间件编码。 */
    @Override
    public String code() {
        return "kafka";
    }

    /**
     * 读取实例内的用户列表。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public List<MiddlewareUserView> list(KubernetesClient client, MiddlewareUserRef ref) {
        // 取本实例已登记的账号名，再与集群标签匹配的 KafkaUser 取交集。
        Map<String, String> platformUsers = UsersSecret.passwords(
                UsersSecret.read(client, ref.namespace(), ref.instanceName()));

        List<MiddlewareUserView> out = new ArrayList<>();
        for (GenericKubernetesResource cr : client.genericKubernetesResources(USER_CRD)
                .inNamespace(ref.namespace()).withLabel(CLUSTER_LABEL, ref.instanceName())
                .list().getItems()) {
            String name = cr.getMetadata().getName();
            if (!platformUsers.containsKey(name)) {
                continue;   // 运维手工建的 KafkaUser 不接管（也不能删）
            }
            out.add(view(name, ref));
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
        // 先确认实例已提供 SCRAM 监听，后续创建的用户依赖这种认证方式。
        requireScramListener(client, ref);
        // 同时检查 KafkaUser 和同名 Secret，避免接管已有账号或凭据。
        requireUserAbsent(client, ref, username);
        // 将新账号关联到目标 Kafka 实例，实际凭据由 Strimzi 生成。
        client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace())
                .resource(userCr(username, ref.instanceName()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        // 口令由 operator 生成（平台传入的被忽略），必须回传真实的那个，否则写进 -users 的是错的
        return awaitSecret(client, ref, username);
    }

    /**
     * 「新增用户」必须真的新建。
     *
     * <p>建 CR 走 SSA 之后它是 upsert —— 重名不会报错，而是把同名 KafkaUser 覆盖掉，
     * 于是「加一个已存在的用户」变成「悄悄重置他的 SCRAM 凭据」并且返回成功。
     * 所以新增路径自己先判存在；{@link #changePassword} 那边靠「删完等它真的没了」保证，无需再查。
     */
    private static void requireUserAbsent(KubernetesClient client, MiddlewareUserRef ref, String username) {
        if (client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace())
                .withName(username).get() != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "用户已存在：" + username);
        }
        if (client.secrets().inNamespace(ref.namespace()).withName(username).get() != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "已有同名 Secret，请更换 Kafka 用户名");
        }
    }

    /**
     * 移除实例内的用户。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public void drop(KubernetesClient client, MiddlewareUserRef ref, String username) {
        Resource<GenericKubernetesResource> user =
                client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace()).withName(username);
        GenericKubernetesResource live = user.get();
        if (live == null || live.getMetadata() == null || live.getMetadata().getLabels() == null
                || !ref.instanceName().equals(live.getMetadata().getLabels().get(CLUSTER_LABEL))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "当前 Kafka 实例中找不到账号 " + username);
        }
        user.delete();
    }

    /**
     * 更新实例用户的口令。
     *
     * @param client 访问目标集群的客户端
     */
    @Override
    public String changePassword(KubernetesClient client, MiddlewareUserRef ref, String username, String newPassword) {
        // Strimzi 只在创建时生成 SCRAM 凭据：删了重建就是"重置口令"（新口令也是 operator 生成）
        requireScramListener(client, ref);
        // 重置会删除并重建用户，因此只允许操作本实例凭据记录中的账号。
        if (!UsersSecret.passwords(UsersSecret.read(client, ref.namespace(), ref.instanceName())).containsKey(username)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "只能重置当前实例中由平台创建的 Kafka 账号");
        }
        // 删除前再核对线上 KafkaUser 的集群标签。
        drop(client, ref, username);
        // 等待旧用户和同名 Secret 都被回收，避免重建后读取到旧口令。
        awaitGone(client, ref, username);
        // 重新绑定原实例，让 Strimzi 为同名用户生成新凭据。
        client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace())
                .resource(userCr(username, ref.instanceName()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        // 核对新 Secret 的集群归属后返回实际口令，供平台同步凭据。
        return awaitSecret(client, ref, username);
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

    static GenericKubernetesResource userCr(String username, String cluster) {
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setApiVersion(USER_CRD.getGroup() + "/" + USER_CRD.getVersion());
        cr.setKind("KafkaUser");
        ObjectMeta meta = new ObjectMeta();
        meta.setName(username);
        meta.setLabels(Map.of(CLUSTER_LABEL, cluster));
        cr.setMetadata(meta);
        cr.setAdditionalProperties(Map.of(
                "spec", Map.of("authentication", Map.of("type", "scram-sha-512"))));
        return cr;
    }

    static MiddlewareUserView view(String username, MiddlewareUserRef ref) {
        MiddlewareUserView v = new MiddlewareUserView();
        v.setUsername(username);
        v.setRole("client");
        v.setBuiltin(false);
        v.setSecretName(username);
        v.setSecretKey("password");
        return v;
    }

    // ---------- 内部 ----------

    /**
     * 存量实例可能还没有 {@code scram} listener（本批之前的 CR 只有 plain）—— 那种情况下
     * operator 仍会生成凭据，但 9093 根本不存在，用户拿到的口令连不上。这里直接拒绝，别产出"假的可用"。
     */
    private static void requireScramListener(KubernetesClient client, MiddlewareUserRef ref) {
        GenericKubernetesResource kafka = client.genericKubernetesResources(KafkaMiddlewareAdapter.KAFKA)
                .inNamespace(ref.namespace()).withName(ref.instanceName()).get();
        if (kafka != null && hasScramListener(kafka)) {
            return;
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "该 Kafka 实例还没有 SASL listener（scram:9093）：请在组件页重放一次实例，再管理用户");
    }

    /** 纯函数：CR 里是否有一条 listener 用 scram-sha-512 认证 */
    static boolean hasScramListener(GenericKubernetesResource kafka) {
        Object spec = kafka.getAdditionalProperties() == null ? null : kafka.getAdditionalProperties().get("spec");
        if (!(spec instanceof Map<?, ?> specMap) || !(specMap.get("kafka") instanceof Map<?, ?> kafkaMap)) {
            return false;
        }
        if (!(kafkaMap.get("listeners") instanceof List<?> listeners)) {
            return false;
        }
        for (Object item : listeners) {
            if (item instanceof Map<?, ?> listener
                    && listener.get("authentication") instanceof Map<?, ?> auth
                    && "scram-sha-512".equals(auth.get("type"))) {
                return true;
            }
        }
        return false;
    }

    /** 等 operator 生成凭据 Secret，返回里面的明文口令。 */
    private static String awaitSecret(KubernetesClient client, MiddlewareUserRef ref, String username) {
        for (int i = 0; i < SECRET_WAIT_SECONDS; i++) {
            Secret secret = client.secrets().inNamespace(ref.namespace()).withName(username).get();
            if (secret == null || secret.getData() == null || secret.getData().get("password") == null) {
                sleep();
                continue;
            }
            // 同名对象可能由另一实例生成，先核对归属再解码。
            if (secret.getMetadata() == null || secret.getMetadata().getLabels() == null
                    || !ref.instanceName().equals(secret.getMetadata().getLabels().get(CLUSTER_LABEL))) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "同名 Secret 不属于当前 Kafka 实例");
            }
            return new String(Base64.getDecoder()
                    .decode(secret.getData().get("password")), StandardCharsets.UTF_8);
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "账号 " + username + " 已创建，但 operator 还没生成凭据 Secret（稍后到 Secret " + username
                        + " 的 password 键查看）");
    }

    private static void awaitGone(KubernetesClient client, MiddlewareUserRef ref, String username) {
        // KafkaUser 和同名 Secret 异步回收。过早重建可能读回旧口令。
        for (int i = 0; i < SECRET_WAIT_SECONDS; i++) {
            if (client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace())
                    .withName(username).get() == null
                    && client.secrets().inNamespace(ref.namespace()).withName(username).get() == null) {
                return;
            }
            sleep();
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "重置口令失败，旧账号 " + username + " 或同名 Secret 尚未删除，请检查 Kafka User Operator");
    }

    private static void sleep() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
        }
    }
}
