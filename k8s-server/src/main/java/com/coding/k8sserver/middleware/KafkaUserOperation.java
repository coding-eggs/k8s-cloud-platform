package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Secret;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

/**
 * 平台凭据 Secret 上每个 Kafka 账号的操作记录。只保存归属和进度，不写入口令。
 *
 * @param instanceId 平台中间件实例标识
 * @param kafkaUid Kafka 资源 UID，防止实例被同名重建后继续旧操作
 * @param username 当前操作的账号名
 * @param action 尚待完成的操作，或已登记状态
 * @param id 本次操作标识，随 KafkaUser 一起创建
 * @param previousUid 重置时允许删除的旧 KafkaUser UID
 * @param userUid 已提交的新 KafkaUser UID，提交前为空
 */
record KafkaUserOperation(String instanceId, String kafkaUid, String username, Action action,
                          UUID id, String previousUid, String userUid) {
    enum Action { CREATE, RESET, ACTIVE }

    static final String OPERATION = "platform.coding/kafka-operation";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static String key(String username) {
        return "platform.coding/kafka-user-" + username;
    }

    /** 旧平台账号没有操作记录，仍须通过原有登记及集群标签校验。损坏的记录不能当成旧账号。 */
    static KafkaUserOperation read(Secret secret, MiddlewareUserRef ref, String username) {
        if (secret == null || secret.getMetadata() == null || secret.getMetadata().getAnnotations() == null) {
            return null;
        }
        String value = secret.getMetadata().getAnnotations().get(key(username));
        if (value == null) {
            return null;
        }
        KafkaUserOperation op;
        try {
            op = JSON.readValue(value, KafkaUserOperation.class);
        } catch (JacksonException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "Kafka 账号操作记录无效，请核对后再操作", failure);
        }
        if (op == null || !username.equals(op.username) || ref.instanceId() == null
                || !ref.instanceId().equals(op.instanceId)
                || op.kafkaUid == null || op.kafkaUid.isBlank() || op.id == null || op.action == null
                || (op.action == Action.RESET && (op.previousUid == null || op.previousUid.isBlank()))
                || (op.action == Action.ACTIVE && (op.userUid == null || op.userUid.isBlank()))) {
            throw mismatch();
        }
        return op;
    }

    String encode() {
        return JSON.writeValueAsString(this);
    }

    KafkaUserOperation bind(String uid) {
        if (uid == null || uid.isBlank() || uid.equals(previousUid) || (userUid != null && !userUid.equals(uid))) {
            throw mismatch();
        }
        return new KafkaUserOperation(instanceId, kafkaUid, username, action, id, previousUid, uid);
    }

    KafkaUserOperation completed() {
        return new KafkaUserOperation(instanceId, kafkaUid, username, Action.ACTIVE, id, null, userUid);
    }

    /** 只接受本次提交的资源。POST 应答丢失时依靠先登记的操作标识识别，已绑定 UID 后还要核对 UID。 */
    boolean matches(GenericKubernetesResource live) {
        ObjectMeta meta = live.getMetadata();
        return meta != null && meta.getDeletionTimestamp() == null && username.equals(meta.getName())
                && meta.getAnnotations() != null && id.toString().equals(meta.getAnnotations().get(OPERATION))
                && meta.getUid() != null && !meta.getUid().isBlank() && !meta.getUid().equals(previousUid)
                && (userUid == null || userUid.equals(meta.getUid()));
    }

    /** 凭据必须指向当前 KafkaUser。未设置属主时，要求 Strimzi 通过 Secret 模板带回本次操作标识。 */
    void requireCredential(ObjectMeta meta) {
        String marker = meta.getAnnotations() == null ? null : meta.getAnnotations().get(OPERATION);
        if (meta.getDeletionTimestamp() != null || !username.equals(meta.getName())
                || (marker != null && !id.toString().equals(marker))) {
            throw mismatch();
        }
        List<OwnerReference> owners = meta.getOwnerReferences();
        if (owners == null || owners.isEmpty()) {
            if (marker == null) {
                throw mismatch();
            }
            return;
        }
        if (owners.stream().noneMatch(owner -> "KafkaUser".equals(owner.getKind())
                && owner.getApiVersion() != null && owner.getApiVersion().startsWith("kafka.strimzi.io/")
                && username.equals(owner.getName()) && userUid.equals(owner.getUid()))) {
            throw mismatch();
        }
    }

    static CloudPlatformException mismatch() {
        return new CloudPlatformException(EnumResponseType.ERROR, "Kafka 账号归属或操作记录不匹配，请核对后再操作");
    }
}
