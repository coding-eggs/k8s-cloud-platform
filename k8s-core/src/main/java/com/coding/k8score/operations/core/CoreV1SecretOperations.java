package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.converter.impl.core.CoreV1SecretConverter;
import com.coding.k8score.operations.NamespacedOperations;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.util.function.Function;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import java.util.LinkedHashMap;
import java.util.Objects;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * corev1 Secret 操作（模式同 CoreV1ConfigMapOperations）
 * <p><b>有意不覆写 {@link NamespacedOperations#listAll}（2026-10-10 决定）</b>：其它命名空间级资源本批都补齐了
 * 跨命名空间列举，Secret 单独保留 —— 现在平台管理员读 Secret 必须显式带<b>已分配的</b> (tenantId, ns) 三元组；
 * 一旦支持 list-all，就变成"读全集群每个命名空间的 Secret"，含 kube-system 里 SA token 那类。那不是能力补齐，
 * 是敏感面扩张，须单独评估后再放开（届时同时要配 {@code platform:secret:list-all} 权限行的显式角色绑定）。
 */
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class CoreV1SecretOperations implements NamespacedOperations<SecretDTO> {

    public final static String apiVersion = "v1";

    private final KubernetesClient client;
    private final CommonConverter<Secret, SecretDTO> converter;
    private final Function<Secret, String> classify;

    /**
     * 未提供用途策略时，所有 Secret 均按 {@code BLOCKED} 处理，禁止查看原值、创建、更新和删除。
     * 需要按用途区分权限时，使用 {@code withPolicy} 返回的实例。
     *
     * @param client 目标集群客户端
     * @param converter 用于常规读写的 Secret 转换器
     */
    public CoreV1SecretOperations(KubernetesClient client, CommonConverter<Secret, SecretDTO> converter) {
        this(client, converter, secret -> "BLOCKED");
    }

    /** 指定读取 Secret 时所用的策略。 */
    public CoreV1SecretOperations withPolicy(Function<Secret, String> policy) {
        return new CoreV1SecretOperations(client, converter, policy);
    }

    private SecretDTO describe(Secret source) {
        if (source == null) {
            return null;
        }
        SecretDTO result = converter.revert(source);
        result.setPurpose(classify.apply(source));
        return result;
    }

    private SecretDTO summary(Secret source) {
        SecretDTO result = describe(source);
        result.setKeys(null);
        return result;
    }

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 按查询条件列出 Secret 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<SecretDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<Secret> items = client.secrets().inNamespace(ns).list(options).getItems();
        // 列表只返回用途等摘要信息，凭据键列表也从响应中移除。
        return items.stream().map(this::summary).toList();
    }

    /**
     * 按名称读取 Secret 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public SecretDTO get(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Secret secret = client.secrets()
                .inNamespace(namespace)
                .withName(name)
                .get();
        return describe(secret);
    }

    /**
     * 按名称读取凭据，仅允许显式查看分类为 GENERAL 的对象。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    public SecretDTO reveal(String namespace, String name) {
        Secret live = required(namespace, name);
        if (!"GENERAL".equals(classify.apply(live))) {
            throw denied("该凭据不允许通过 Secret 页面查看原值");
        }
        return CoreV1SecretConverter.reveal(live);
    }

    private Secret required(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw denied("缺少命名空间或名称");
        }
        Secret live = client.secrets().inNamespace(namespace).withName(name).get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        return live;
    }

    private static CloudPlatformException denied(String reason) {
        return new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, reason);
    }

    private void checkMutable(Secret target) {
        String purpose = classify.apply(target);
        // 通用表单只维护原有的业务类型，允许 Pod 引用不授予凭据管理权限。
        boolean editable = "GENERAL".equals(purpose) || SecretDTO.PURPOSE_USER_TLS.equals(purpose)
                || SecretDTO.PURPOSE_USER_PULL.equals(purpose);
        if (!editable || "platform-registry-pull".equals(target.getMetadata().getName())) {
            throw denied("该凭据受保护，请通过所属服务维护");
        }
    }

    private static void checkInput(SecretDTO input) {
        if (input.getLabels() != null && input.getLabels().keySet().stream().anyMatch(k -> k.startsWith("platform.coding/"))) {
            throw denied("不能通过通用 Secret 设置平台托管标签");
        }
        if (input.getData() != null && input.getData().values().stream().anyMatch(v ->
                v == null || "******".equals(v) || "••••••".equals(v))) {
            throw denied("不能提交掩码，请保留原值或输入新值");
        }
    }

    /**
     * 创建 Secret 资源。
     *
     * @return 创建操作的返回结果
     */
    @Override
    public SecretDTO create(SecretDTO secret) {
        // 在转换前拒绝平台托管标签和掩码占位符，防止它们作为实际内容写入。
        checkInput(secret);
        // 将请求中的明文键值写入 stringData，交给集群编码，避免重复转换。
        Secret in = converter.convert(secret);
        // 按转换后的对象判定用途，受保护的凭据不能从通用创建入口写入。
        checkMutable(in);
        try {
            // 返回集群创建结果的摘要，避免将提交的凭据值回显给调用方。
            return summary(client.secrets().inNamespace(secret.getNamespace()).resource(in).create());
        } catch (KubernetesClientException e) {
            if (e.getCode() == 409) {
                throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
            }
            throw new CloudPlatformException(EnumResponseType.ERROR, "Secret 创建失败，请检查类型、键名和数据格式");
        }
    }

    static Secret merge(Secret live, SecretDTO delta) {
        checkInput(delta);
        if (!StringUtils.hasText(delta.getResourceVersion())
                || !Objects.equals(delta.getResourceVersion(), live.getMetadata().getResourceVersion())) {
            throw denied("Secret 已更改，请刷新后重试");
        }
        if (!Objects.equals(live.getType(), delta.getType())) {
            throw denied("不能更改 Secret 类型");
        }
        LinkedHashMap<String, String> data = new LinkedHashMap<String, String>();
        if (live.getData() != null) {
            data.putAll(live.getData());
        }
        if (delta.getRemovedKeys() != null) {
            for (String key : delta.getRemovedKeys()) {
                if (delta.getData() != null && delta.getData().containsKey(key)) {
                    throw denied("同一键不能同时删除和替换");
                }
                data.remove(key);
            }
        }
        // 未变更的二进制数据保持原编码，只有新内容通过 stringData 写入。
        return new SecretBuilder(live).editMetadata().withLabels(delta.getLabels()).endMetadata()
                .withImmutable(delta.getImmutable() == null ? live.getImmutable() : delta.getImmutable())
                .withData(data).withStringData(delta.getData()).build();
    }

    /**
     * 更新 Secret 资源。
     *
     * @return 更新操作的返回结果
     */
    @Override
    public SecretDTO update(SecretDTO secret) {
        // 必须读取线上 Secret，后续按它的实际用途和当前版本检查更新。
        Secret live = required(secret.getNamespace(), secret.getName());
        // 先检查旧对象，避免通过更换标签绕过原有保护。
        checkMutable(live);
        // 核对版本和类型后应用删除与替换项，未修改的键沿用线上编码。
        Secret next = merge(live, secret);
        // 合并后再次检查用途，避免普通对象被改成通用入口禁止维护的凭据。
        checkMutable(next);
        try {
            // 带原版本提交更新，集群确认后只返回摘要。
            return summary(client.secrets().inNamespace(secret.getNamespace()).resource(next)
                    .lockResourceVersion(secret.getResourceVersion()).update());
        } catch (KubernetesClientException e) {
            throw new CloudPlatformException(EnumResponseType.ERROR, e.getCode() == 409
                    ? "Secret 已更改，请刷新后重试" : "Secret 更新失败，请检查不可变设置和数据格式");
        }
    }

    /**
     * 删除指定的 Secret 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        Secret live = required(namespace, name);
        checkMutable(live);
        // 按通过用途校验的对象版本删除，避免删除检查后已被修改的 Secret。
        client.secrets().inNamespace(namespace).resource(live)
                .lockResourceVersion(live.getMetadata().getResourceVersion()).delete();
    }

    /**
     * 导出 YAML 格式的 Secret 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Secret secret = client.secrets()
                .inNamespace(namespace)
                .withName(name)
                .get();
        return Serialization.asYaml(CoreV1SecretConverter.displayCopy(secret));
    }

}
