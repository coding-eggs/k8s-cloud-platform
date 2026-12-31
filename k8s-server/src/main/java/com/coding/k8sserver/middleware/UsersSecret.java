package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * 平台建的账号存在哪：Secret {@code <实例名>-users}。
 *
 * <p>布局：key = 用户名、value = 口令；角色放 {@code role.<用户名>}（同一 Secret，不落库）。
 *
 * <p>只覆盖"平台建的账号"；内置账号（MySQL root / ES elastic / Milvus root…）的口令在
 * 各家 operator 自己的 Secret 里，由适配器负责写回，**不进这里** —— 否则
 * "平台建的账号 = 这个 Secret 里有 key"的识别规则会把内置账号也算进去。
 */
final class UsersSecret {
    private static final int MAX_ATTEMPTS = 3;

    /** 角色键前缀：口令读取要跳过它们 */
    static final String ROLE_PREFIX = "role.";

    private UsersSecret() {
    }

    static String name(String instanceName) {
        return instanceName + "-users";
    }

    /** 读全部非空口令（用户名 → 明文）；Secret 不存在返回空 map。 */
    static Map<String, String> passwords(Secret secret) {
        Map<String, String> out = new LinkedHashMap<>();
        if (secret == null || secret.getData() == null) {
            return out;
        }
        secret.getData().forEach((k, v) -> {
            if (k.startsWith(ROLE_PREFIX) || v == null || v.isBlank()) {
                return;
            }
            out.put(k, decode(v));
        });
        return out;
    }

    /** 读角色（用户名 → 角色）；没记过的账号不出现在结果里。 */
    static Map<String, String> roles(Secret secret) {
        Map<String, String> out = new LinkedHashMap<>();
        if (secret == null || secret.getData() == null) {
            return out;
        }
        secret.getData().forEach((k, v) -> {
            if (k.startsWith(ROLE_PREFIX) && v != null && !v.isBlank()) {
                out.put(k.substring(ROLE_PREFIX.length()), decode(v));
            }
        });
        return out;
    }

    /** 只带口令（角色留空）—— create 不带角色时用。 */
    static Map<String, String> merge(Map<String, String> base64Data, String username, String password) {
        return mergePassword(base64Data, username, password);
    }

    /** 新建账号：口令 + 角色一起写。 */
    static Map<String, String> merge(Map<String, String> base64Data, String username,
                                     String password, String role) {
        Map<String, String> out = mergePassword(base64Data, username, password);
        if (role != null && !role.isBlank()) {
            out.put(ROLE_PREFIX + username, encode(role));
        }
        return out;
    }

    /** 只改口令（角色保持原样）。 */
    static Map<String, String> mergePassword(Map<String, String> base64Data, String username, String password) {
        Map<String, String> out = new LinkedHashMap<>(base64Data == null ? Map.of() : base64Data);
        out.put(username, encode(password));
        return out;
    }

    /** 去掉一个账号（口令 + 角色两条）。 */
    static Map<String, String> without(Map<String, String> base64Data, String username) {
        Map<String, String> out = new LinkedHashMap<>(base64Data == null ? Map.of() : base64Data);
        out.remove(username);
        out.remove(ROLE_PREFIX + username);
        return out;
    }

    static Secret read(KubernetesClient client, String namespace, String instanceName) {
        return client.secrets().inNamespace(namespace).withName(name(instanceName)).get();
    }

    /** 首个账号只允许新建，其他请求已先登记时须用它们写入的版本合并。 */
    static void put(KubernetesClient client, String namespace, String instanceName,
                    String username, String password, String role) {
        Secret original = read(client, namespace, instanceName);
        mutate(client, namespace, instanceName, original, username, data -> merge(data, username, password, role));
    }

    /** 沿用确认过平台登记的快照，避免检查后再次读取时把已经移除的账号补回去。 */
    static void putPassword(KubernetesClient client, String namespace, String instanceName, Secret original,
                            String username, String password) {
        mutate(client, namespace, instanceName, original, username, data -> mergePassword(data, username, password));
    }

    /** 从删除产品账号前的登记版本开始清理。并发新增其他账号时不能直接删除整个 Secret。 */
    static void remove(KubernetesClient client, String namespace, String instanceName, Secret original, String username) {
        mutate(client, namespace, instanceName, original, username, data -> without(data, username));
    }

    /** 仅重试凭据的版本冲突，不重复调用中间件。其他账号的并发写入由新快照带回。 */
    private static void mutate(KubernetesClient client, String namespace, String instanceName, Secret original,
                               String username, UnaryOperator<Map<String, String>> change) {
        Secret current = original;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            // 同名替换、正在删除或目标账号已变化时，原请求不能继续写入。
            checkSnapshot(original, current, username);
            Map<String, String> updated = change.apply(data(current));
            try {
                write(client, namespace, instanceName, current, updated);
                return;
            } catch (KubernetesClientException failure) {
                // 只有明确的冲突可重新合并，连接中断等结果不明时不重复提交。
                current = rereadAfterConflict(client, namespace, instanceName, attempt, failure);
            }
        }
    }

    private static Secret rereadAfterConflict(KubernetesClient client, String namespace, String instanceName,
                                              int attempt, KubernetesClientException failure) {
        if (failure.getCode() != 409) {
            // 保留原调用方对权限拒绝、连接失败和结果不明的分类。
            throw failure;
        }
        if (attempt >= MAX_ATTEMPTS) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "平台凭据同步未确认，请核对账号状态", failure);
        }
        return read(client, namespace, instanceName);
    }

    private static Map<String, String> data(Secret secret) {
        return secret == null || secret.getData() == null ? Map.of() : secret.getData();
    }

    /** 更新依赖版本，重试还须确认资源 UID、目标口令和角色仍与首次读取一致。 */
    private static void checkSnapshot(Secret original, Secret current, String username) {
        if (current == null && original == null) {
            return;
        }
        if (current == null || current.getMetadata() == null || current.getMetadata().getDeletionTimestamp() != null
                || !StringUtils.hasText(current.getMetadata().getResourceVersion())
                || !StringUtils.hasText(current.getMetadata().getUid())
                || (original != null && !current.getMetadata().getUid().equals(original.getMetadata().getUid()))
                || !Objects.equals(data(current).get(username), data(original).get(username))
                || !Objects.equals(data(current).get(ROLE_PREFIX + username), data(original).get(ROLE_PREFIX + username))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "平台凭据或账号已变化，请核对后再操作");
        }
    }

    private static void write(KubernetesClient client, String namespace, String instanceName, Secret current,
                              Map<String, String> data) {
        if (current == null) {
            Secret created = new SecretBuilder().withNewMetadata().withName(name(instanceName))
                    .withNamespace(namespace).addToLabels("platform.coding/managed-by", "middleware")
                    .endMetadata().withData(data).build();
            client.secrets().inNamespace(namespace).resource(created).create();
            return;
        }
        if (data.isEmpty()) {
            // 删除最后一项也必须带版本条件，防止误删读取后刚登记的其他账号。
            client.secrets().inNamespace(namespace).resource(current).lockResourceVersion().delete();
            return;
        }
        // 以集群返回的资源为底稿，保留标签、标注和其他账号的登记信息。
        Secret next = new SecretBuilder(current).withData(data).build();
        client.secrets().inNamespace(namespace).resource(next).lockResourceVersion().update();
    }

    private static String encode(String plain) {
        return Base64.getEncoder().encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }
}
