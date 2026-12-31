package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO.Action;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO.Preview;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO.Request;
import com.coding.k8score.operations.core.AdmissionWebhookOperations.Hook;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.StatusDetails;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ServiceReference;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.V1AdmissionRegistrationAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;

import java.util.*;

/** 管理单个条目。变更只发送有版本前置条件的最小补丁，不保存含凭据的配置副本。 */
@RequiredArgsConstructor
final class WebhookMaintenance {
    private static final String PAUSE = "platform.coding.com/paused";
    private final KubernetesClient client;
    /**
     * 当前配置中的目标 Webhook 以及它在列表中的位置。
     *
     * @param resource 当前配置资源
     * @param hook 待维护的 Webhook
     * @param index 在配置列表中的下标
     * @param size 配置中的 Webhook 总数
     */
    private record Live(HasMetadata resource, Hook hook, int index, int size) {}


    static boolean paused(Hook hook) {
        return hook.conditions().stream().anyMatch(c -> PAUSE.equals(c.getName()) && "false".equals(c.getExpression()));
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }

    private Live load(Request r) {
        if (r.name() == null || r.name().isBlank() || r.configuration() == null
                || r.configuration().length() > 253 || r.configuration().contains("..")
                || !r.configuration().matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?") || r.type() == null
                || r.uid() == null || r.uid().isBlank() || r.resourceVersion() == null || r.resourceVersion().isBlank()) {
            throw error("缺少有效的配置名称、UID 或资源版本，请刷新");
        }
        V1AdmissionRegistrationAPIGroupDSL api = client.admissionRegistration().v1();
        HasMetadata resource = switch (r.type()) {
            case "Validating" -> api.validatingWebhookConfigurations().withName(r.configuration()).get();
            case "Mutating" -> api.mutatingWebhookConfigurations().withName(r.configuration()).get();
            default -> throw error("未知的准入 Webhook 类型");
        };
        if (resource == null || resource.getMetadata().getDeletionTimestamp() != null
                || !r.uid().equals(resource.getMetadata().getUid())
                || !r.resourceVersion().equals(resource.getMetadata().getResourceVersion())) {
            throw error("Webhook 配置已变化或已删除，请刷新后重新确认");
        }
        List<Hook> hooks = AdmissionWebhookOperations.hooks(resource);
        for (int i = 0; i < hooks.size(); i++) {
            if (hooks.get(i).name().equals(r.name())) {
                return new Live(resource, hooks.get(i), i, hooks.size());
            }
        }
        throw error("Webhook 条目不存在，请刷新");
    }

    Preview preview(Request r) {
        Live live;
        try {
            live = load(r);
        } catch (KubernetesClientException e) {
            throw error("读取 Webhook 配置失败（状态码 " + e.getCode() + "）");
        }
        Hook hook = live.hook();
        boolean cluster = hook.rules().stream().anyMatch(rule -> !"Namespaced".equals(rule.getScope()));
        List<String> namespaces = List.of();
        if (hook.rules().stream().anyMatch(rule -> !"Cluster".equals(rule.getScope()))) {
            try {
                LabelSelector selector = hook.namespaceSelector();
                NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> ns = client.namespaces();
                NamespaceList list = selector == null ? ns.list() : ns.withLabelSelector(selector).list();
                namespaces = list.getItems().stream().map(n -> n.getMetadata().getName()).sorted().toList();
            } catch (KubernetesClientException ex) {
                namespaces = null; // 未知与无匹配明确区分，不影响查看 YAML 或故障恢复。
            }
        }
        return new Preview(yaml(live), namespaces, cluster, live.size());
    }

    private static String yaml(Live live) {
        JsonNode copy = Serialization.jsonMapper().valueToTree(live.resource());
        ObjectNode selected = (ObjectNode) copy.path("webhooks").get(live.index());
        ObjectNode config = selected.withObject("/clientConfig");
        config.remove("caBundle");
        if (config.has("url")) {
            config.put("url", WebhookBackends.origin(config.path("url").asText()));
        }
        if (config.has("service")) {
            config.withObject("/service").remove("path");
        }
        for (JsonNode condition : selected.path("matchConditions")) {
            ((ObjectNode) condition).put("expression", "******");
        }
        LinkedHashMap<String, Object> view = new LinkedHashMap<String, Object>();
        view.put("apiVersion", live.resource().getApiVersion());
        view.put("kind", live.resource().getKind());
        view.put("metadata", Map.of("name", live.hook().metadata().getName()));
        view.put("webhooks", List.of(selected));
        return Serialization.asYaml(view);
    }

    /** 校验并提交指定 Webhook 的维护变更。 */
    String change(Request r) {
        if (r.action() == null || r.name() == null || !r.name().equals(r.confirmation())) {
            throw error("请确认操作并输入完整的 Webhook 名称");
        }
        try {
            Live live = load(r);
            Hook hook = live.hook();
            // 清理前再次确认 Service 缺失。只有最后一项才删除整份配置。
            if (r.action() == Action.CLEANUP && deleteIfLastHook(live, r)) {
                return "CLEANUP " + summary(hook) + " -> delete configuration";
            }
            List<Map<String, Object>> patch = patch(hook, live.index(), r);
            HasMetadata saved =
                    client.resource(live.resource()).patch(PatchContext.of(PatchType.JSON), Serialization.asJson(patch));
            List<Hook> updated = AdmissionWebhookOperations.hooks(saved);
            Optional<Hook> after = updated.stream().filter(h -> r.name().equals(h.name())).findFirst();
            if (r.action() == Action.CLEANUP && after.isEmpty() && saved != null
                    && updated.size() == live.size() - 1) {
                return "CLEANUP " + summary(hook) + " -> remove hook";
            }
            if (after.isEmpty() || !matches(after.get(), r)) {
                throw error("API Server 未返回预期状态，请刷新并核对集群版本和组件托管情况");
            }
            return r.action() + " " + summary(hook) + " -> " + summary(after.get());
        } catch (KubernetesClientException e) {
            // API Server 的错误正文可能携带完整回调地址。
            throw error("Webhook 变更失败（状态码 " + e.getCode() + "），请刷新并核对版本、权限和集群能力");
        }
    }

    /** 仍有其他条目时返回 false，由调用方只移除当前条目。 */
    private boolean deleteIfLastHook(Live live, Request r) {
        ServiceReference svc = live.hook().config().getService();
        if (svc == null || client.services().inNamespace(svc.getNamespace()).withName(svc.getName()).get() != null) {
            throw error("仅可清理再次确认 Service 缺失的条目");
        }
        if (live.size() != 1) {
            return false;
        }
        // 使用请求中的版本锁，防止并发变更后误删配置。
        List<StatusDetails> result =
                client.resource(live.resource()).lockResourceVersion(r.resourceVersion()).delete();
        if (result.isEmpty()) {
            throw error("配置已不存在，请刷新");
        }
        return true;
    }

    private static String summary(Hook h) {
        return (paused(h) ? "paused " : "active ") + Objects.requireNonNullElse(h.failure(), "Fail") + "/"
                + Objects.requireNonNullElse(h.timeout(), 10) + "s";
    }

    private static boolean matches(Hook h, Request r) {
        return switch (r.action()) {
            case PAUSE -> paused(h);
            case RESUME -> !paused(h);
            case UPDATE -> r.failurePolicy().equals(h.failure()) && r.timeoutSeconds().equals(h.timeout());
            case CLEANUP -> false;
        };
    }

    private static Map<String, Object> operation(String op, String path, Object value) {
        return Map.of("op", op, "path", path, "value", value);
    }

    /** 构造维护操作所需的局部更新。 */
    private static List<Map<String, Object>> patch(Hook hook, int index, Request r) {
        String base = "/webhooks/" + index;
        List<Map<String, Object>> patch = new ArrayList<>();
        // 先核对 UID，避免同名重建的 Webhook 配置收到旧请求。
        patch.add(operation("test", "/metadata/uid", r.uid()));
        // 再核对读取时的资源版本，配置已经变化时整份补丁都不应生效。
        patch.add(operation("test", "/metadata/resourceVersion", r.resourceVersion()));
        // 最后确认该位置仍对应目标 Webhook，后续更新和删除都使用这个位置。
        patch.add(operation("test", base + "/name", r.name()));
        switch (r.action()) {
            case UPDATE -> {
                if (!("Fail".equals(r.failurePolicy()) || "Ignore".equals(r.failurePolicy()))
                        || r.timeoutSeconds() == null || r.timeoutSeconds() < 1 || r.timeoutSeconds() > 30) {
                    throw error("失败策略限 Fail 或 Ignore，超时范围为 1 至 30 秒");
                }
                patch.add(operation("add", base + "/failurePolicy", r.failurePolicy()));
                patch.add(operation("add", base + "/timeoutSeconds", r.timeoutSeconds()));
            }
            case PAUSE -> {
                if (hook.conditions().size() >= 64 || hook.conditions().stream().anyMatch(c -> PAUSE.equals(c.getName()))) {
                    throw error("停用条件已存在或匹配条件已达上限");
                }
                Map<String, String> marker = Map.of("name", PAUSE, "expression", "false");
                // 没有匹配条件时创建列表，已有条件时仅追加平台停用标记。
                patch.add(hook.conditions().isEmpty()
                        ? operation("add", base + "/matchConditions", List.of(marker))
                        : operation("add", base + "/matchConditions/-", marker));
            }
            case RESUME -> {
                if (!paused(hook)) {
                    throw error("未发现平台停用条件，请刷新");
                }
                for (int i = 0; i < hook.conditions().size(); i++) {
                    if (PAUSE.equals(hook.conditions().get(i).getName())) {
                        // 恢复时只删除平台添加的停用条件，保留原来的匹配规则。
                        patch.add(Map.of("op", "remove", "path", base + "/matchConditions/" + i));
                        break;
                    }
                }
            }
            case CLEANUP -> patch.add(Map.of("op", "remove", "path", base));
        }
        return patch;
    }
}
