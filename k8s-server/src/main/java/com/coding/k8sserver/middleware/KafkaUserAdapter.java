package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.coding.k8sserver.middleware.KafkaUserOperation.Action;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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

    /** 每个阶段最多查询 10 轮，每轮未就绪时等待一秒。 */
    private static final int POLL_ATTEMPTS = 10;
    private static final String BEFORE_CREATE = "Kafka 账号创建已中断，尚未提交创建请求";
    private static final String BEFORE_DELETE = "Kafka 口令重置已中断，尚未提交删除请求";
    private static final String WAITING_FOR_DELETE = "已提交旧账号删除请求，等待删除时中断，尚未重建，请重试改口令";

    /** 返回适用的中间件编码。 */
    @Override
    public String code() {
        return "kafka";
    }

    @Override
    public boolean managesUsersSecret() {
        return true;
    }

    /** 只列出平台登记的账号。重置期间旧资源可能已消失，保留该账号的改密入口供显式重试。 */
    @Override
    public List<MiddlewareUserView> list(KubernetesClient client, MiddlewareUserRef ref) {
        Secret platform = KafkaUserRegistry.read(client, ref);
        Map<String, String> registered = UsersSecret.passwords(platform);
        Map<String, GenericKubernetesResource> users = new LinkedHashMap<>();
        // 保持原有集群标签过滤，运维手工创建的用户不能只凭标签进入平台列表。
        for (GenericKubernetesResource user : client.genericKubernetesResources(USER_CRD)
                .inNamespace(ref.namespace()).withLabel(CLUSTER_LABEL, ref.instanceName()).list().getItems()) {
            users.put(user.getMetadata().getName(), user);
        }
        List<MiddlewareUserView> out = new ArrayList<>();
        for (String name : users.keySet()) {
            if (registered.containsKey(name) && visible(platform, ref, name, users.get(name))) {
                out.add(view(name, ref));
            }
        }
        // 未完成创建的账号尚未登记，只能重试新增。仅补回有重置记录且仍有平台登记的账号。
        for (String name : registered.keySet()) {
            if (!users.containsKey(name) && visible(platform, ref, name, null)) {
                out.add(view(name, ref));
            }
        }
        return out;
    }

    private static boolean visible(Secret platform, MiddlewareUserRef ref, String name, GenericKubernetesResource user) {
        KafkaUserOperation op = KafkaUserOperation.read(platform, ref, name);
        if (op == null) {
            return user != null;
        }
        if (user == null) {
            return op.action() == Action.RESET && op.userUid() == null;
        }
        return op.matches(user) || (op.action() == Action.RESET && op.userUid() == null
                && op.previousUid().equals(user.getMetadata().getUid()));
    }

    /** 相同实例、账号的新增请求可继续尚未登记的创建，已登记的账号仍拒绝重复创建。 */
    @Override
    public String create(KubernetesClient client, MiddlewareUserRef ref, String username, String password, String role) {
        checkInterrupted(BEFORE_CREATE);
        // 先核对 SCRAM 监听和线上 Kafka UID，再读取当前账号的操作记录。
        String kafkaUid = requireScramListener(client, ref);
        checkInterrupted(BEFORE_CREATE);
        KafkaUserRegistry registry = new KafkaUserRegistry(client, ref, username);
        KafkaUserOperation op = registry.operation();
        if (registry.registered() || (op != null && op.action() != Action.CREATE)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "用户已存在：" + username);
        }
        checkInterrupted(BEFORE_CREATE);
        GenericKubernetesResource live = user(client, ref, username).get();
        // 未完成的创建只能认领本次操作产生的用户，不能覆盖同名用户或已有 Secret。
        if (op == null) {
            requireAbsent(client, ref, username, live);
            op = new KafkaUserOperation(ref.instanceId(), kafkaUid, username, Action.CREATE,
                    UUID.randomUUID(), null, null);
            registry.remember(op);
        } else if (!op.kafkaUid().equals(kafkaUid)) {
            throw KafkaUserOperation.mismatch();
        } else if (live == null) {
            requireAbsent(client, ref, username, null);
        }
        // 用户已经提交时只补登记，尚未提交才新建。
        return finish(client, ref, registry, op, live, role);
    }

    private static void requireAbsent(KubernetesClient client, MiddlewareUserRef ref, String username,
                                      GenericKubernetesResource live) {
        if (live != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "用户已存在：" + username);
        }
        checkInterrupted(BEFORE_CREATE);
        if (client.secrets().inNamespace(ref.namespace()).withName(username).get() != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "已有同名 Secret，请更换 Kafka 用户名");
        }
        checkInterrupted(BEFORE_CREATE);
    }

    /** 未完成重置时禁止直接删除。删除线上账号和清理平台登记都携带核验时的版本。 */
    @Override
    public void drop(KubernetesClient client, MiddlewareUserRef ref, String username) {
        KafkaUserRegistry registry = new KafkaUserRegistry(client, ref, username);
        KafkaUserOperation op = registry.operation();
        if (!registry.registered() || (op != null && op.action() != Action.ACTIVE)) {
            throw KafkaUserOperation.mismatch();
        }
        Resource<GenericKubernetesResource> resource = user(client, ref, username);
        GenericKubernetesResource live = resource.get();
        // 旧账号沿用平台登记与集群标签校验，新账号还须匹配已登记的 UID。
        requireOwnedUser(live, ref);
        if (op != null) {
            if (!op.matches(live)) {
                throw KafkaUserOperation.mismatch();
            }
            requireCurrentCluster(client, ref, op, "Kafka 账号删除已中断，尚未提交删除请求");
        }
        resource.lockResourceVersion(live.getMetadata().getResourceVersion()).delete();
        registry.remove();
    }

    private static Resource<GenericKubernetesResource> user(KubernetesClient client, MiddlewareUserRef ref,
                                                            String username) {
        return client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace()).withName(username);
    }

    private static void requireOwnedUser(GenericKubernetesResource live, MiddlewareUserRef ref) {
        ObjectMeta meta = live == null ? null : live.getMetadata();
        if (meta == null || meta.getLabels() == null || !ref.instanceName().equals(meta.getLabels().get(CLUSTER_LABEL))
                || meta.getUid() == null || meta.getUid().isBlank() || meta.getResourceVersion() == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "当前 Kafka 实例中找不到可确认归属的账号");
        }
    }

    /** 重置前记录允许删除的旧 UID，重试时按当前资源决定继续等待、重建或只补登记。 */
    @Override
    public String changePassword(KubernetesClient client, MiddlewareUserRef ref, String username, String newPassword) {
        checkInterrupted(BEFORE_DELETE);
        String kafkaUid = requireScramListener(client, ref);
        checkInterrupted(BEFORE_DELETE);
        KafkaUserRegistry registry = new KafkaUserRegistry(client, ref, username);
        if (!registry.registered()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "只能重置当前实例中由平台创建的 Kafka 账号");
        }
        checkInterrupted(BEFORE_DELETE);
        Resource<GenericKubernetesResource> resource = user(client, ref, username);
        GenericKubernetesResource live = resource.get();
        checkInterrupted(BEFORE_DELETE);
        // 先将重置意图和旧用户 UID 持久化，登记失败时不得提交删除。
        KafkaUserOperation op = prepareReset(registry, ref, username, kafkaUid, live);
        // 只有本次记录中的旧用户允许删除。已重建的账号直接进入凭据核对。
        if (live == null || (live.getMetadata() != null && op.previousUid().equals(live.getMetadata().getUid()))) {
            if (op.userUid() != null) {
                throw KafkaUserOperation.mismatch();
            }
            // 登记意图后若同名实例发生过替换，不能继续删除旧用户。
            requireCurrentCluster(client, ref, op, BEFORE_DELETE);
            deletePrevious(resource, live, ref);
            // 等到旧账号及同名 Secret 均消失才允许重建。
            awaitGone(client, ref, username);
            live = null;
        }
        return finish(client, ref, registry, op, live, null);
    }

    private static KafkaUserOperation prepareReset(KafkaUserRegistry registry, MiddlewareUserRef ref, String name,
                                                   String kafkaUid, GenericKubernetesResource live) {
        KafkaUserOperation prior = registry.operation();
        if (prior != null && (!prior.kafkaUid().equals(kafkaUid) || prior.action() == Action.CREATE)) {
            throw KafkaUserOperation.mismatch();
        }
        if (prior != null && prior.action() == Action.RESET) {
            return prior;
        }
        // 首次发起重置必须看到归属匹配的旧用户。仅凭遗留的平台口令不能补建账号。
        requireOwnedUser(live, ref);
        if (live.getMetadata().getDeletionTimestamp() != null || (prior != null && !prior.matches(live))) {
            throw KafkaUserOperation.mismatch();
        }
        KafkaUserOperation pending = new KafkaUserOperation(ref.instanceId(), kafkaUid, name,
                Action.RESET, UUID.randomUUID(), live.getMetadata().getUid(), null);
        registry.remember(pending);
        return pending;
    }

    private static void deletePrevious(Resource<GenericKubernetesResource> resource, GenericKubernetesResource live,
                                       MiddlewareUserRef ref) {
        if (live == null) {
            return;
        }
        requireOwnedUser(live, ref);
        if (live.getMetadata().getDeletionTimestamp() == null) {
            checkInterrupted(BEFORE_DELETE);
            resource.lockResourceVersion(live.getMetadata().getResourceVersion()).delete();
        }
    }

    /** 创建与重置均只接收本次用户所属的实际凭据，提交成功后不再允许通过新增取回口令。 */
    private static String finish(KubernetesClient client, MiddlewareUserRef ref, KafkaUserRegistry registry,
                                 KafkaUserOperation op, GenericKubernetesResource live, String role) {
        boolean reset = op.action() == Action.RESET;
        String submitted = reset ? "Kafka 账号重建请求已提交" : "Kafka 账号创建请求已提交";
        String interrupted = submitted + "，等待凭据时中断，请核对后重试原操作";
        // POST 响应不确定时，重试必须先匹配原操作标识，不能覆盖同名用户。
        if (live != null) {
            requireOwnedUser(live, ref);
            if (!op.matches(live)) {
                throw KafkaUserOperation.mismatch();
            }
        } else {
            // 删除和重建之间可能经历多轮等待，写入前再次确认 Kafka 仍是原实例。
            requireCurrentCluster(client, ref, op,
                    reset ? "Kafka 口令重置已中断，旧账号及同名 Secret 已删除，尚未重建" : BEFORE_CREATE);
            live = createUser(client, ref, op);
        }
        checkInterrupted(interrupted);
        // 在等待凭据前绑定 UID。即使有人复制原操作标识替换同名用户，后续也能识别。
        if (op.userUid() == null) {
            op = op.bind(live.getMetadata().getUid());
            registry.remember(op);
        }
        String password = awaitSecret(client, ref, op, submitted);
        // 等待期间实例或用户可能已被替换，登记前重新核对两者的 UID 和本次操作。
        requireCurrentCluster(client, ref, op, interrupted);
        GenericKubernetesResource current = readDuringWait(user(client, ref, op.username()), interrupted);
        requireOwnedUser(current, ref);
        if (!op.matches(current)) {
            throw KafkaUserOperation.mismatch();
        }
        registry.complete(op, password, role);
        return password;
    }

    private static void requireCurrentCluster(KubernetesClient client, MiddlewareUserRef ref, KafkaUserOperation op,
                                              String interrupted) {
        Resource<GenericKubernetesResource> kafka = client.genericKubernetesResources(KafkaMiddlewareAdapter.KAFKA)
                .inNamespace(ref.namespace()).withName(ref.instanceName());
        GenericKubernetesResource current = readDuringWait(kafka, interrupted);
        if (current == null || current.getMetadata() == null || current.getMetadata().getDeletionTimestamp() != null
                || !op.kafkaUid().equals(current.getMetadata().getUid())) {
            throw KafkaUserOperation.mismatch();
        }
    }

    private static GenericKubernetesResource createUser(KubernetesClient client, MiddlewareUserRef ref,
                                                        KafkaUserOperation op) {
        if (op.userUid() != null) {
            throw KafkaUserOperation.mismatch();
        }
        Map<String, String> marker = Map.of(KafkaUserOperation.OPERATION, op.id().toString());
        GenericKubernetesResource cr = userCr(op.username(), ref.instanceName(), marker);
        try {
            // 只允许新建，查重后出现的同名资源由 API Server 拒绝，不允许覆盖。
            return client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace()).resource(cr).create();
        } catch (KubernetesClientException failure) {
            if (failure.getCode() == 409) {
                throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "Kafka 账号已存在，请核对后重试原操作");
            }
            throw failure;
        }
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
        return userCr(username, cluster, Map.of());
    }

    private static GenericKubernetesResource userCr(String username, String cluster, Map<String, String> marker) {
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setApiVersion(USER_CRD.getGroup() + "/" + USER_CRD.getVersion());
        cr.setKind("KafkaUser");
        ObjectMeta meta = new ObjectMeta();
        meta.setName(username);
        meta.setLabels(Map.of(CLUSTER_LABEL, cluster));
        cr.setMetadata(meta);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("authentication", Map.of("type", "scram-sha-512"));
        if (!marker.isEmpty()) {
            // 同一标识同时写入 KafkaUser 和 Strimzi 凭据模板，允许核对无属主引用的 Secret。
            meta.setAnnotations(marker);
            spec.put("template", Map.of("secret", Map.of("metadata", Map.of("annotations", marker))));
        }
        cr.setAdditionalProperty("spec", spec);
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
    private static String requireScramListener(KubernetesClient client, MiddlewareUserRef ref) {
        GenericKubernetesResource kafka = client.genericKubernetesResources(KafkaMiddlewareAdapter.KAFKA)
                .inNamespace(ref.namespace()).withName(ref.instanceName()).get();
        if (kafka != null && hasScramListener(kafka)) {
            if (ref.instanceId() == null || ref.instanceId().isBlank() || kafka.getMetadata() == null
                    || kafka.getMetadata().getUid() == null || kafka.getMetadata().getUid().isBlank()) {
                throw KafkaUserOperation.mismatch();
            }
            return kafka.getMetadata().getUid();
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

    /** 创建和重建均需等待实际口令。中断只能停止等待，无法撤销已经提交的 KafkaUser。 */
    private static String awaitSecret(KubernetesClient client, MiddlewareUserRef ref, KafkaUserOperation op,
                                      String submitted) {
        String interrupted = submitted + "，等待凭据时中断，请核对后重试原操作";
        Resource<Secret> credential = client.secrets().inNamespace(ref.namespace()).withName(op.username());
        for (int i = 0; i < POLL_ATTEMPTS; i++) {
            // 每轮读取最新 Secret，读取期间收到中断时不能返回口令供平台登记。
            Secret secret = readDuringWait(credential, interrupted);
            // 空口令仍未就绪，不能登记平台凭据或将本次操作标为完成。
            String password = operatorPassword(secret, ref, op);
            if (password != null && !password.isBlank()) {
                return password;
            }
            sleep(interrupted);
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                submitted + "，等待有效凭据超时，请核对同名 Secret 的 password 键后重试原操作");
    }

    /** 同名 Secret 可能由另一实例生成，必须先核对归属，再解码口令。 */
    private static String operatorPassword(Secret secret, MiddlewareUserRef ref, KafkaUserOperation op) {
        if (secret == null || secret.getData() == null || secret.getData().get("password") == null) {
            return null;
        }
        if (secret.getMetadata() == null || secret.getMetadata().getLabels() == null
                || !ref.instanceName().equals(secret.getMetadata().getLabels().get(CLUSTER_LABEL))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "同名 Secret 不属于当前 Kafka 实例");
        }
        // 同一实例的旧凭据也可能延迟回收，需进一步确认属主 UID 或本次模板标识。
        op.requireCredential(secret.getMetadata());
        return new String(Base64.getDecoder().decode(secret.getData().get("password")), StandardCharsets.UTF_8);
    }

    private static void awaitGone(KubernetesClient client, MiddlewareUserRef ref, String username) {
        Resource<GenericKubernetesResource> user =
                client.genericKubernetesResources(USER_CRD).inNamespace(ref.namespace()).withName(username);
        Resource<Secret> credential = client.secrets().inNamespace(ref.namespace()).withName(username);
        for (int i = 0; i < POLL_ATTEMPTS; i++) {
            // KafkaUser 已消失后才查询同名 Secret，只有两者都已回收才允许重建。
            if (readDuringWait(user, WAITING_FOR_DELETE) == null
                    && readDuringWait(credential, WAITING_FOR_DELETE) == null) {
                return;
            }
            sleep(WAITING_FOR_DELETE);
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "重置口令等待删除超时，旧账号 " + username + " 或同名 Secret 尚未删除，请检查 Kafka User Operator");
    }

    /** Fabric8 在等待 HTTP 响应时被中断会包装异常，其他集群拒绝仍沿用原处理。 */
    private static <T extends HasMetadata> T readDuringWait(Resource<T> resource, String interrupted) {
        checkInterrupted(interrupted);
        try {
            T value = resource.get();
            checkInterrupted(interrupted);
            return value;
        } catch (KubernetesClientException failure) {
            if (Thread.currentThread().isInterrupted()) {
                throw FailureDiagnostics.technical(EnumResponseType.ERROR, interrupted, failure);
            }
            throw failure;
        }
    }

    /** 在集群调用之间检查取消信号，不清除调用线程的中断标记。 */
    private static void checkInterrupted(String message) {
        if (Thread.currentThread().isInterrupted()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, message);
        }
    }

    private static void sleep(String interrupted) {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            // sleep 抛出异常时会清除中断标记，恢复后立即结束本阶段，禁止继续轮询。
            Thread.currentThread().interrupt();
            throw new CloudPlatformException(EnumResponseType.ERROR, interrupted);
        }
    }
}
