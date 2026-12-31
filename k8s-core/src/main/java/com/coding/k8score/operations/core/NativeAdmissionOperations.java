package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ExtensionSourceDTO;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO.*;
import com.fasterxml.jackson.databind.JsonNode;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.StatusDetails;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.FieldValidateable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.WritableOperation;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.coding.common.models.k8s.dto.NativeAdmissionDTO.Kind.*;

/** 只允许两种集群资源。保留原始 spec，避免编辑时丢失新版本字段。 */
@RequiredArgsConstructor
public final class NativeAdmissionOperations {
    private static final String GROUP = "admissionregistration.k8s.io";
    private final KubernetesClient client;

    private MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
    api(Kind kind) {
        String plural = switch (kind) {
            case ValidatingAdmissionPolicy -> "validatingadmissionpolicies";
            case ValidatingAdmissionPolicyBinding -> "validatingadmissionpolicybindings";
        };
        return client.genericKubernetesResources(new ResourceDefinitionContext.Builder()
                .withGroup(GROUP).withVersion("v1").withNamespaced(false)
                .withKind(kind.name()).withPlural(plural).build());
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }

    private static CloudPlatformException failure(KubernetesClientException e) {
        return switch (e.getCode()) {
            case 403 -> error("集群拒绝访问，请核对原生准入策略和绑定的 RBAC 权限及准入限制");
            case 409 -> error("资源已存在或版本发生变化，请刷新后重新预检");
            case 400, 422 -> {
                StatusDetails details = e.getStatus() == null ? null : e.getStatus().getDetails();
                String field = details == null || details.getCauses() == null ? "" : details.getCauses().stream()
                        .map(c -> c.getField()).filter(Objects::nonNull)
                        .filter(f -> f.matches("[a-zA-Z0-9.\\[\\]_-]{1,160}")).findFirst().orElse("");
                yield error("API Server 校验未通过 " + field + "，请检查字段、匹配规则和 CEL 表达式");
            }
            default -> error("原生准入策略操作失败（HTTP " + e.getCode() + "），请刷新并核对集群状态");
        };
    }

    /**
     * 按查询条件列出 NativeAdmission 资源。
     *
     * @return 符合条件的资源列表
     */
    public NativeAdmissionDTO list() {
        try {
            return new NativeAdmissionDTO(true, entries(ValidatingAdmissionPolicy), entries(ValidatingAdmissionPolicyBinding));
        } catch (KubernetesClientException e) {
            // 用 404 区分接口不可用和请求成功但没有策略两种情况。
            if (e.getCode() == 404) {
                return new NativeAdmissionDTO(false, List.of(), List.of());
            }
            throw failure(e);
        }
    }

    private List<Entry> entries(Kind kind) {
        return api(kind).list().getItems().stream().map(item -> entry(kind, item))
                .sorted(Comparator.comparing(Entry::name)).toList();
    }

    @SuppressWarnings("unchecked")
    private static Entry entry(Kind kind, GenericKubernetesResource item) {
        ObjectMeta meta = item.getMetadata();
        ExtensionSourceDTO source = WebhookBackends.source(meta);
        String managed = meta.getLabels().getOrDefault("platform.coding/managed-by", source.managedBy());
        if (source.releaseName() != null || source.releaseNamespace() != null) {
            managed = "Helm";
        }
        if (!meta.getOwnerReferences().isEmpty()) {
            managed = meta.getOwnerReferences().getFirst().getKind();
        }
        if (managed != null && managed.isBlank()) {
            managed = "外部管理";
        }
        if (meta.getDeletionTimestamp() != null) {
            managed = "正在删除";
        }
        JsonNode status = Serialization.jsonMapper().valueToTree(item.getAdditionalProperties().get("status"));
        List<String> warnings = new ArrayList<>();
        for (JsonNode warning : status.path("typeChecking").path("expressionWarnings")) {
            warnings.add(warning.path("fieldRef").asText() + " " + warning.path("warning").asText());
        }
        boolean pending = kind == ValidatingAdmissionPolicy && meta.getGeneration() != null
                && status.path("observedGeneration").asLong() < meta.getGeneration();
        Map<String, Object> spec = (Map<String, Object>) item.getAdditionalProperties().get("spec");
        return new Entry(kind, meta.getName(), meta.getUid(), meta.getResourceVersion(), managed, spec, warnings, pending);
    }

    /** 预览准入配置变更，供提交前核对影响范围。 */
    public Preview preview(Request request) {
        return execute(request, false);
    }

    /** 向集群提交准入配置变更。 */
    public void change(Request request) {
        execute(request, true);
    }

    /** 复用准入策略的预览与写入流程，按调用参数决定是否提交。 */
    private Preview execute(Request r, boolean commit) {
        if (r.kind() == null || r.action() == null || !validName(r.name())) {
            throw error("请核对资源类型、操作和名称");
        }
        if (commit && !r.name().equals(r.confirmation())) {
            throw error("请准确输入目标资源名称");
        }
        try {
            MixedOperation<GenericKubernetesResource,
                    GenericKubernetesResourceList, Resource<GenericKubernetesResource>> resources = api(r.kind());
            // 更新或删除先复核 UID、版本和托管归属，创建只构造待校验的对象。
            GenericKubernetesResource item = prepareTarget(r, resources);
            NativeAdmissionDTO.Entry target = entry(r.kind(), item);
            List<NativeAdmissionDTO.Entry> related = dependencies(target, r.action());
            Resource<GenericKubernetesResource> resource = resources.resource(item);
            WritableOperation<GenericKubernetesResource> dry = resource.dryRun();
            // 预览和提交都先执行 dryRun，以服务端返回的实际规格校验关联策略。
            GenericKubernetesResource checked = switch (r.action()) {
                case CREATE -> dry.fieldValidation(FieldValidateable.Validation.STRICT).create();
                case UPDATE -> dry.fieldValidation(FieldValidateable.Validation.STRICT).update();
                case DELETE -> {
                    dry.delete();
                    yield item;
                }
            };
            NativeAdmissionDTO.Entry effective = entry(r.kind(), checked);
            Map<String, Object> spec = effective.spec();
            if (r.kind() == ValidatingAdmissionPolicyBinding && !Objects.equals(
                    target.spec().get("policyName"), spec.get("policyName"))) {
                throw error("预检返回的关联策略发生变化，请核对集群准入配置");
            }
            String id = digest(Arrays.asList(r.clusterId(), r.action(), r.kind(), r.name(), r.uid(), r.resourceVersion(),
                    r.spec(), spec, related.stream().map(b -> List.of(b.uid(), b.resourceVersion())).toList()));
            if (commit) {
                // 提交前重新预检，只有内容和关联资源均与上次预览一致时才写入。
                commitPreview(r, resources, item, id);
            }
            List<NativeAdmissionDTO.Entry> bindings =
                    r.kind() == ValidatingAdmissionPolicy ? related : List.of(effective);
            LinkedHashMap<String, Object> view = new LinkedHashMap<String, Object>();
            view.put("apiVersion", GROUP + "/v1");
            view.put("kind", r.kind().name());
            view.put("metadata", Map.of("name", r.name()));
            view.put("spec", spec);
            return new Preview(Serialization.asYaml(view), bindings.stream().map(Entry::name).toList(),
                    bindings.stream().anyMatch(b -> b.spec().get("validationActions") instanceof List<?> actions
                            && actions.contains("Deny")), id);
        } catch (KubernetesClientException e) {
            throw failure(e);
        }
    }

    /** 构造预检目标，删除沿用线上规格，不接收请求中的替换值。 */
    private GenericKubernetesResource prepareTarget(Request r,
            MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList,
                    Resource<GenericKubernetesResource>> resources) {
        GenericKubernetesResource item;
        if (r.action() == Action.CREATE) {
            item = new GenericKubernetesResource();
            item.setApiVersion(GROUP + "/v1");
            item.setKind(r.kind().name());
            item.setMetadata(new ObjectMetaBuilder().withName(r.name()).build());
        } else {
            item = resources.withName(r.name()).get();
            if (item == null || r.uid() == null || !r.uid().equals(item.getMetadata().getUid())
                    || r.resourceVersion() == null || !r.resourceVersion().equals(item.getMetadata().getResourceVersion())) {
                throw error("资源已变化或已删除，请刷新后重新预检");
            }
            if (entry(r.kind(), item).managedBy() != null) {
                throw error("资源由其他组件管理或正在删除，仅可查看");
            }
        }
        if (r.action() != Action.DELETE) {
            if (r.spec() == null || r.spec().isEmpty()) {
                throw error("请填写 spec");
            }
            item.setAdditionalProperty("spec", r.spec());
        }
        return item;
    }

    /** 创建使用严格字段校验，更新和删除仍使用请求指定的版本锁。 */
    private void commitPreview(Request r, MixedOperation<GenericKubernetesResource,
            GenericKubernetesResourceList, Resource<GenericKubernetesResource>> resources,
            GenericKubernetesResource item, String id) {
        if (!id.equals(r.previewId())) {
            throw error("内容或关联资源已变化，请重新预检");
        }
        switch (r.action()) {
            case CREATE -> resources.resource(item).fieldValidation(FieldValidateable.Validation.STRICT).create();
            case UPDATE -> resources.resource(item).lockResourceVersion(r.resourceVersion()).update();
            case DELETE -> resources.resource(item).lockResourceVersion(r.resourceVersion()).delete();
        }
    }

    // 新建同名策略也可能激活遗留绑定，预检和提交均需核对。
    private List<Entry> dependencies(Entry target, Action action) {
        if (target.kind() == ValidatingAdmissionPolicy) {
            List<NativeAdmissionDTO.Entry> bindings = entries(ValidatingAdmissionPolicyBinding).stream()
                    .filter(b -> target.name().equals(b.spec().get("policyName"))).toList();
            if (action == Action.DELETE && !bindings.isEmpty()) {
                throw error("请先解除所有关联绑定，再删除策略");
            }
            return bindings;
        }
        if (action == Action.DELETE) {
            return List.of();
        }
        if (!(target.spec().get("policyName") instanceof String policy) || !validName(policy)) {
            throw error("请选择策略");
        }
        GenericKubernetesResource parent = api(ValidatingAdmissionPolicy).withName(policy).get();
        if (parent == null || parent.getMetadata().getDeletionTimestamp() != null) {
            throw error("引用的策略不存在或正在删除");
        }
        return List.of(entry(ValidatingAdmissionPolicy, parent));
    }

    private static boolean validName(String name) {
        return name != null && name.length() <= 253 && !name.contains("..")
                && name.matches("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?");
    }

    private static String digest(Object snapshot) {
        try {
            byte[] json = Serialization.asJson(snapshot).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
