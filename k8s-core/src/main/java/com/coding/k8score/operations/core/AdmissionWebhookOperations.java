package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.ExtensionSourceDTO;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.MutatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.MatchCondition;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.MutatingWebhook;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.RuleWithOperations;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ServiceReference;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhook;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.V1AdmissionRegistrationAPIGroupDSL;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;

import java.util.*;
import java.util.stream.Collectors;

/** 清单与维护共用同一份 Webhook 字段映射，不直接访问回调目标。 */
@RequiredArgsConstructor
public class AdmissionWebhookOperations {
    private final KubernetesClient client;

    /**
     * 单个 Webhook 及其所在配置的元数据。
     *
     * @param type Webhook 类型
     * @param metadata 配置资源的元数据
     * @param name Webhook 名称
     * @param config Webhook 客户端配置
     * @param failure 调用失败策略
     * @param timeout 调用超时时间
     * @param match 匹配策略
     * @param namespaceSelector 命名空间选择器
     * @param objectSelector 对象选择器
     * @param conditions 匹配条件
     * @param rules 准入规则
     */
    record Hook(String type, ObjectMeta metadata, String name, WebhookClientConfig config,
                        String failure, Integer timeout, String match, LabelSelector namespaceSelector,
                        LabelSelector objectSelector, List<MatchCondition> conditions, List<RuleWithOperations> rules) {}

    /** 预览准入配置变更，供提交前核对影响范围。 */
    public AdmissionWebhookDTO.Preview preview(AdmissionWebhookDTO.Request request) {
        return new WebhookMaintenance(client).preview(request);
    }

    /** 向集群提交准入配置变更。 */
    public String change(AdmissionWebhookDTO.Request request) {
        return new WebhookMaintenance(client).change(request);
    }

    static List<Hook> hooks(HasMetadata configuration) {
        List<Hook> hooks = new ArrayList<>();
        if (configuration instanceof ValidatingWebhookConfiguration c) {
            for (ValidatingWebhook h : c.getWebhooks()) {
                hooks.add(new Hook("Validating", c.getMetadata(), h.getName(), h.getClientConfig(),
                        h.getFailurePolicy(), h.getTimeoutSeconds(), h.getMatchPolicy(), h.getNamespaceSelector(),
                        h.getObjectSelector(), h.getMatchConditions(), h.getRules()));
            }
        }
        if (configuration instanceof MutatingWebhookConfiguration c) {
            for (MutatingWebhook h : c.getWebhooks()) {
                hooks.add(new Hook("Mutating", c.getMetadata(), h.getName(), h.getClientConfig(),
                        h.getFailurePolicy(), h.getTimeoutSeconds(), h.getMatchPolicy(), h.getNamespaceSelector(),
                        h.getObjectSelector(), h.getMatchConditions(), h.getRules()));
            }
        }
        return hooks;
    }

    /**
     * 按查询条件列出 AdmissionWebhook 资源。
     *
     * @return 符合条件的资源列表
     */
    public List<AdmissionWebhookDTO> list() {
        V1AdmissionRegistrationAPIGroupDSL api = client.admissionRegistration().v1();
        List<Hook> hooks = new ArrayList<>();
        for (ValidatingWebhookConfiguration c : api.validatingWebhookConfigurations().list().getItems()) {
            hooks.addAll(hooks(c));
        }
        for (MutatingWebhookConfiguration c : api.mutatingWebhookConfigurations().list().getItems()) {
            hooks.addAll(hooks(c));
        }
        Map<String, Set<String>> targets = new HashMap<>();
        for (Hook hook : hooks) {
            ServiceReference ref = hook.config().getService();
            if (ref != null) {
                targets.computeIfAbsent(ref.getNamespace(), ignored -> new HashSet<>()).add(ref.getName());
            }
        }
        WebhookBackends backends = new WebhookBackends(client, targets);
        return hooks.stream().map(h -> describe(h, backends)).toList();
    }

    private static AdmissionWebhookDTO describe(Hook h, WebhookBackends backends) {
        ObjectMeta m = h.metadata();
        ServiceReference ref = h.config().getService();
        WebhookBackends.Target target = ref == null ? WebhookBackends.url(h.config().getUrl())
                : backends.service(ref.getNamespace(), ref.getName(), ref.getPort());
        List<AdmissionWebhookDTO.Rule> rules = h.rules().stream().map(r -> new AdmissionWebhookDTO.Rule(r.getOperations(),
                r.getApiGroups(), r.getApiVersions(), r.getResources(), Objects.requireNonNullElse(r.getScope(), "*"))).toList();
        String owner = m.getOwnerReferences().stream().map(o -> o.getKind() + "/" + o.getName())
                .collect(Collectors.joining(", "));
        ExtensionSourceDTO source = WebhookBackends.source(m);
        return new AdmissionWebhookDTO(h.type(), m.getName(), h.name(), m.getUid(), m.getResourceVersion(),
                WebhookMaintenance.paused(h),
                m.getCreationTimestamp(), source.managedBy(), owner,
                source.releaseName(), source.releaseNamespace(), source.component(), source.controller(),
                source.controllerGroup(), target.serviceSource(),
                target.address(), target.status(), Objects.requireNonNullElse(h.failure(), "Fail"), Objects.requireNonNullElse(h.timeout(), 10),
                Objects.requireNonNullElse(h.match(), "Equivalent"), selector(h.namespaceSelector()),
                selector(h.objectSelector()), h.conditions().stream().map(MatchCondition::getName).toList(), rules);
    }

    private static String selector(LabelSelector selector) {
        if (selector == null || (selector.getMatchLabels().isEmpty() && selector.getMatchExpressions().isEmpty())) {
            return null;
        }
        return Serialization.asYaml(selector).replaceFirst("^---\\s*", "").strip();
    }
}
