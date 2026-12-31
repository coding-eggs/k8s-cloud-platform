package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.LinkedHashMap;
import java.util.Map;

/** 单次请求内的 Kafka 账号登记快照。操作记录与口令共用一个 Secret，以版本条件保护其他账号和并发重试。 */
final class KafkaUserRegistry {
    private static final String MANAGED_BY = "platform.coding/managed-by";
    private final KubernetesClient client;
    private final MiddlewareUserRef ref;
    private final String username;
    private Secret snapshot;

    KafkaUserRegistry(KubernetesClient client, MiddlewareUserRef ref, String username) {
        this.client = client;
        this.ref = ref;
        this.username = username;
        snapshot = read(client, ref);
    }

    /** 仅接受平台中间件管理的凭据。手工创建的同名 Secret 不能用来授权账号操作。 */
    static Secret read(KubernetesClient client, MiddlewareUserRef ref) {
        Secret secret = UsersSecret.read(client, ref.namespace(), ref.instanceName());
        if (secret == null) {
            return null;
        }
        if (secret.getMetadata() == null || secret.getMetadata().getDeletionTimestamp() != null
                || secret.getMetadata().getResourceVersion() == null || secret.getMetadata().getLabels() == null
                || !"middleware".equals(secret.getMetadata().getLabels().get(MANAGED_BY))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Kafka 平台凭据 Secret 归属不明，请核对后再操作");
        }
        return secret;
    }

    boolean registered() {
        return UsersSecret.passwords(snapshot).containsKey(username);
    }

    KafkaUserOperation operation() {
        return KafkaUserOperation.read(snapshot, ref, username);
    }

    /** 先持久化操作意图或新用户 UID，保留原凭据。版本冲突时停止后续操作。 */
    void remember(KafkaUserOperation op) {
        save(op, snapshot == null ? Map.of() : snapshot.getData(), "Kafka 账号操作记录未确认，请重试原操作");
    }

    /** 在同一次有版本条件的更新中登记实际口令并结束待恢复状态。 */
    void complete(KafkaUserOperation op, String password, String role) {
        // 重置只改口令，保留原角色。创建同时登记角色。
        Map<String, String> data = op.action() == KafkaUserOperation.Action.CREATE
                ? UsersSecret.merge(snapshot.getData(), username, password, role)
                : UsersSecret.mergePassword(snapshot.getData(), username, password);
        save(op.completed(), data, "Kafka 账号已提交，平台凭据同步未确认，请核对后重试原操作");
    }

    /** 删除单个账号时保留其他账号的待恢复记录，即使它们还没有口令。 */
    void remove() {
        Map<String, String> left = UsersSecret.without(snapshot.getData(), username);
        Map<String, String> annotations = annotationsWithoutUser();
        if (left.isEmpty() && annotations.isEmpty()) {
            client.secrets().inNamespace(ref.namespace()).resource(snapshot).lockResourceVersion().delete();
            return;
        }
        save(null, left, "Kafka 账号已删除，平台登记清理未确认，请核对");
    }

    private Map<String, String> annotationsWithoutUser() {
        Map<String, String> current = snapshot == null ? null : snapshot.getMetadata().getAnnotations();
        Map<String, String> copy = new LinkedHashMap<>(current == null ? Map.of() : current);
        copy.remove(KafkaUserOperation.key(username));
        return copy;
    }

    private void save(KafkaUserOperation op, Map<String, String> data, String failureMessage) {
        // 保留共用 Secret 的其他标注，避免某个账号完成操作时覆盖另一个账号的恢复记录。
        Map<String, String> annotations = annotationsWithoutUser();
        if (op != null) {
            annotations.put(KafkaUserOperation.key(username), op.encode());
        }
        Secret next = snapshot == null ? new SecretBuilder().withNewMetadata()
                .withName(UsersSecret.name(ref.instanceName())).withNamespace(ref.namespace())
                .addToLabels(MANAGED_BY, "middleware").endMetadata().build()
                : new SecretBuilder(snapshot).build();
        next.getMetadata().setAnnotations(annotations);
        next.setData(data);
        if (Thread.currentThread().isInterrupted()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Kafka 账号操作已中断，请核对后重试原操作");
        }
        try {
            // 首次登记只允许新建。后续写入锁定上次读取或写入得到的版本，不在冲突后覆盖新数据。
            Secret saved = snapshot == null ? client.secrets().inNamespace(ref.namespace()).resource(next).create()
                    : client.secrets().inNamespace(ref.namespace()).resource(next).lockResourceVersion().update();
            if (saved == null || saved.getMetadata() == null || saved.getMetadata().getResourceVersion() == null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, failureMessage);
            }
            next.getMetadata().setResourceVersion(saved.getMetadata().getResourceVersion());
            snapshot = next;
        } catch (KubernetesClientException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, failureMessage, failure);
        }
    }
}
