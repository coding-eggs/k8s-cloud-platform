package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.MutatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.MatchCondition;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.RuleWithOperations;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;

import java.util.*;
import java.util.stream.Collectors;

/** 清单与维护共用同一份 Webhook 字段映射，不直接访问回调目标。 */
@RequiredArgsConstructor
public class AdmissionWebhookOperations {
    private final KubernetesClient client;

    record Hook(String type, ObjectMeta metadata, String name, WebhookClientConfig config,
                        String failure, Integer timeout, String match, LabelSelector namespaceSelector,
                        LabelSelector objectSelector, List<MatchCondition> conditions, List<RuleWithOperations> rules) {}

    public AdmissionWebhookDTO.Preview preview(AdmissionWebhookDTO.Request request) {
        return new WebhookMaintenance(client).preview(request);
    }

    public String change(AdmissionWebhookDTO.Request request) {
        return new WebhookMaintenance(client).change(request);
    }

    static List<Hook> hooks(HasMetadata configuration) {
        List<Hook> hooks = new ArrayList<>();
        if (configuration instanceof ValidatingWebhookConfiguration c) {
            for (var h : c.getWebhooks()) {
                hooks.add(new Hook("Validating", c.getMetadata(), h.getName(), h.getClientConfig(),
                        h.getFailurePolicy(), h.getTimeoutSeconds(), h.getMatchPolicy(), h.getNamespaceSelector(),
                        h.getObjectSelector(), h.getMatchConditions(), h.getRules()));
            }
        }
        if (configuration instanceof MutatingWebhookConfiguration c) {
            for (var h : c.getWebhooks()) {
                hooks.add(new Hook("Mutating", c.getMetadata(), h.getName(), h.getClientConfig(),
                        h.getFailurePolicy(), h.getTimeoutSeconds(), h.getMatchPolicy(), h.getNamespaceSelector(),
                        h.getObjectSelector(), h.getMatchConditions(), h.getRules()));
            }
        }
        return hooks;
    }

    public List<AdmissionWebhookDTO> list() {
        var api = client.admissionRegistration().v1();
        List<Hook> hooks = new ArrayList<>();
        for (var c : api.validatingWebhookConfigurations().list().getItems()) hooks.addAll(hooks(c));
        for (var c : api.mutatingWebhookConfigurations().list().getItems()) hooks.addAll(hooks(c));
        Map<String, Set<String>> targets = new HashMap<>();
        for (var hook : hooks) {
            var ref = hook.config().getService();
            if (ref != null) targets.computeIfAbsent(ref.getNamespace(), ignored -> new HashSet<>()).add(ref.getName());
        }
        var backends = new WebhookBackends(client, targets);
        return hooks.stream().map(h -> describe(h, backends)).toList();
    }

    private static AdmissionWebhookDTO describe(Hook h, WebhookBackends backends) {
        var m = h.metadata();
        var ref = h.config().getService();
        var target = ref == null ? WebhookBackends.url(h.config().getUrl())
                : backends.service(ref.getNamespace(), ref.getName(), ref.getPort());
        var rules = h.rules().stream().map(r -> new AdmissionWebhookDTO.Rule(r.getOperations(),
                r.getApiGroups(), r.getApiVersions(), r.getResources(), Objects.requireNonNullElse(r.getScope(), "*"))).toList();
        String owner = m.getOwnerReferences().stream().map(o -> o.getKind() + "/" + o.getName())
                .collect(Collectors.joining(", "));
        var source = WebhookBackends.source(m);
        String gpuNamespace = WebhookMaintenance.protectedHook(h) ? m.getOwnerReferences().stream()
                .filter(o -> "Namespace".equals(o.getKind()) && "v1".equals(o.getApiVersion())
                        && ("platform-gpu-quota." + o.getUid()).equals(m.getName()))
                .map(o -> o.getName()).findFirst().orElse(null) : null;
        return new AdmissionWebhookDTO(h.type(), m.getName(), h.name(), m.getUid(), m.getResourceVersion(),
                WebhookMaintenance.paused(h), WebhookMaintenance.protectedHook(h),
                m.getCreationTimestamp(), source.managedBy(), owner,
                source.releaseName(), source.releaseNamespace(), source.component(), source.controller(),
                source.controllerGroup(), target.serviceSource(), gpuNamespace,
                target.address(), target.status(), Objects.requireNonNullElse(h.failure(), "Fail"), Objects.requireNonNullElse(h.timeout(), 10),
                Objects.requireNonNullElse(h.match(), "Equivalent"), selector(h.namespaceSelector()),
                selector(h.objectSelector()), h.conditions().stream().map(MatchCondition::getName).toList(), rules);
    }

    private static String selector(LabelSelector selector) {
        if (selector == null || (selector.getMatchLabels().isEmpty() && selector.getMatchExpressions().isEmpty())) return null;
        return Serialization.asYaml(selector).replaceFirst("^---\\s*", "").strip();
    }
}
