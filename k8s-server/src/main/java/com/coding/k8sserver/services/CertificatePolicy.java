package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issue;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Policy;
import com.coding.k8sserver.services.CertificateAccess.Scope;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/**
 * 授权与原生准入保护一起保存。命名空间重建、重新分配、规则被改动后，旧授权不可用。
 * 租户 SA 不需要也不应获得 cert-manager CR 写权限。
 */
@Component
public class CertificatePolicy {
    private static final String GROUP = "admissionregistration.k8s.io";
    private static final String GRANT = "platform.coding/certificate-policy";
    static final String ALLOCATION = "platform.coding/certificate-allocation";
    private static final String OWNER = "platform.coding/certificate-namespace-uid";
    private static final String PROBE = "platform-cert-probe-";
    private static final String DENY = "Certificate writes require the platform certificate service";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ResourceDefinitionContext POLICY = definition("ValidatingAdmissionPolicy");
    private static final ResourceDefinitionContext BINDING = definition("ValidatingAdmissionPolicyBinding");
    private final String controller;

    /**
     * 将证书控制器的服务账号转换为 Kubernetes 用户名，供准入策略识别控制器发起的请求。
     * 配置格式不匹配时抛出 {@code CloudPlatformException}，不接受缺少命名空间的账号名。
     *
     * @param sa 格式为 {@code namespace:name} 的服务账号标识
     */
    public CertificatePolicy(@Value("${platform.certificates.controller-service-account:cert-manager:cert-manager}") String sa) {
        if (!sa.matches("[a-z0-9-]+:[a-z0-9.-]+")) {
            throw invalid("证书控制器服务账号格式应为 namespace:name");
        }
        controller = "system:serviceaccount:" + sa;
    }

    private static ResourceDefinitionContext definition(String kind) {
        return new ResourceDefinitionContext.Builder().withGroup(GROUP).withVersion("v1").withKind(kind)
                .withPlural(kind.endsWith("Policy") ? "validatingadmissionpolicies" : "validatingadmissionpolicybindings")
                .withNamespaced(false).build();
    }

    /** 保存证书授权策略。 */
    public void save(Scope s, Policy input) {
        if (s.tenant()) {
            throw invalid("只有平台管理员能设置签发策略");
        }
        if (input.enabled() && s.allocation() == null) {
            throw invalid("只能向已分配且有效的租户命名空间授权");
        }
        MixedOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> policy =
                s.client().genericKubernetesResources(POLICY);
        MixedOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> binding =
                s.client().genericKubernetesResources(BINDING);
        String name = name(s);
        GenericKubernetesResource live = policy.withName(name).get();
        if (live != null) {
            // 授权和撤销都须先确认现有策略属于当前命名空间的 UID。
            checkOwner(live, s);
        }
        if (!input.enabled()) {
            if (live != null) {
                // 撤销申请权限后保留保护，避免重新开放原生 API。
                live.getMetadata().getAnnotations().remove(GRANT);
                live.getMetadata().getAnnotations().remove(ALLOCATION);
                policy.resource(live).lockResourceVersion().update();
            }
            return;
        }
        Policy grant = CertificateRules.validate(input);
        GenericKubernetesResource existing = binding.withName(name).get();
        if (existing != null) {
            // 既有绑定要同时核对空间归属和绑定规则，不能按同名对象直接覆盖。
            checkOwner(existing, s);
            if (!bindingSpec(s).equals(existing.get("spec"))) {
                throw invalid("准入绑定已被修改，请检查 " + name);
            }
        }
        if (live == null) {
            live = object(POLICY, s);
        }
        live.getMetadata().getAnnotations().put(ALLOCATION, s.allocation());
        live.getMetadata().getAnnotations().put(GRANT, JSON.writeValueAsString(grant));
        live.setAdditionalProperty("spec", spec(s));
        if (live.getMetadata().getResourceVersion() == null) {
            policy.resource(live).create();
        }
        else {
            policy.resource(live).lockResourceVersion().update();
        }
        if (existing == null) {
            GenericKubernetesResource desired = object(BINDING, s);
            desired.setAdditionalProperty("spec", bindingSpec(s));
            binding.resource(desired).create();
        }
    }

    /** 读取证书授权策略。 */
    public Policy read(Scope s) {
        if (s.allocation() == null) {
            return null;
        }
        GenericKubernetesResource live = s.client().genericKubernetesResources(POLICY).withName(name(s)).get();
        if (live == null) {
            return null;
        }
        // 先核对策略所属的命名空间 UID，再以分配 ID 排除旧租户留下的授权。
        checkOwner(live, s);
        Map<String, String> annotations = live.getMetadata().getAnnotations();
        if (!s.allocation().equals(annotations.get(ALLOCATION)) || !annotations.containsKey(GRANT)) {
            return null;
        }
        Policy grant = JSON.readValue(annotations.get(GRANT), Policy.class);
        if (!s.cluster().equals(grant.clusterId()) || !s.ns().equals(grant.namespace()) || !grant.enabled()) {
            return null;
        }
        GenericKubernetesResource binding = s.client().genericKubernetesResources(BINDING).withName(name(s)).get();
        if (binding == null) {
            return null;
        }
        // 绑定也须属于当前空间，策略和绑定的实际规则都匹配时才能采用授权。
        checkOwner(binding, s);
        if (!spec(s).equals(live.get("spec")) || !bindingSpec(s).equals(binding.get("spec"))) {
            throw invalid("集群准入保护与签发策略不一致，请管理员核对 " + name(s));
        }
        return CertificateRules.validate(grant);
    }

    /** 检查证书操作是否符合当前策略。 */
    public void authorize(Scope s, Issue request) {
        // 读取并核对现行策略及其绑定，再检查申请的签发者、有效期和名称范围。
        CertificateRules.authorize(read(s), request);
        // 使用不会落库的专用名称确认准入绑定已生效。RBAC 拒绝或其他规则的拒绝都不能代替该结果。
        GenericKubernetesResource probe = CertificateManagement.certificate(s, request);
        probe.getMetadata().setName(PROBE + UUID.randomUUID());
        try {
            s.client().genericKubernetesResources(CertificateManagement.CERT).inNamespace(s.ns())
                    .resource(probe).dryRun().create();
        } catch (KubernetesClientException e) {
            if (e.getCode() == 403 && e.getMessage() != null && e.getMessage().contains(name(s))
                    && e.getMessage().contains(DENY)) {
                return;
            }
            throw e;
        }
        throw invalid("命名空间的原生准入保护尚未生效，请稍后再试");
    }

    private static String name(Scope s) { return "platform-certificates." + s.uid(); }

    private static void checkOwner(GenericKubernetesResource obj, Scope s) {
        ObjectMeta meta = obj.getMetadata();
        if (meta.getDeletionTimestamp() != null || meta.getAnnotations() == null ||
                !Objects.equals(meta.getAnnotations().get(OWNER), s.uid()) ||
                meta.getOwnerReferences().stream().noneMatch(r -> s.uid().equals(r.getUid()) &&
                        "Namespace".equals(r.getKind()) && s.ns().equals(r.getName()))) {
            throw invalid("存在非本命名空间管理的同名准入资源：" + name(s));
        }
    }

    private static GenericKubernetesResource object(ResourceDefinitionContext type, Scope s) {
        GenericKubernetesResource obj = new GenericKubernetesResource();
        obj.setApiVersion(GROUP + "/v1");
        obj.setKind(type.getKind());
        obj.setMetadata(new ObjectMetaBuilder().withName(name(s)).addToAnnotations(OWNER, s.uid())
                .addNewOwnerReference().withApiVersion("v1").withKind("Namespace")
                .withName(s.ns()).withUid(s.uid()).endOwnerReference().build());
        return obj;
    }

    private static Map<String,Object> bindingSpec(Scope s) {
        return Map.of("policyName", name(s), "validationActions", List.of("Deny"));
    }

    Map<String,Object> spec(Scope s) {
        Map<String, Object> match = Map.of("namespaceSelector", Map.of("matchLabels", Map.of("kubernetes.io/metadata.name", s.ns())),
                "objectSelector", Map.of(), "matchPolicy", "Equivalent", "resourceRules", List.of(
                rule("cert-manager.io", List.of("certificates", "certificates/status", "issuers", "issuers/status",
                        "certificaterequests", "certificaterequests/status", "certificaterequests/approval")),
                rule("acme.cert-manager.io", List.of("orders", "orders/status", "challenges", "challenges/status"))));
        // controller 可生成底层请求，但 Ingress/Gateway 注解不得代租户创建 Certificate。
        String expression = "(request.operation == 'DELETE' && has(namespaceObject.metadata.deletionTimestamp)) || "
                + "(!(request.operation == 'CREATE' && has(request.dryRun) && request.dryRun && "
                + "has(object.metadata.name) && object.metadata.name.startsWith('" + PROBE + "')) && ("
                + "authorizer.group('admissionregistration.k8s.io').resource('validatingadmissionpolicies').check('update').allowed()"
                + " || (request.userInfo.username == '" + controller + "' && "
                + "(request.subResource == 'status' || request.resource.resource in ['certificaterequests','orders','challenges']))))";
        return Map.of("failurePolicy", "Fail", "matchConstraints", match,
                "validations", List.of(Map.of("expression", expression, "message", DENY, "reason", "Forbidden")));
    }

    private static Map<String,Object> rule(String group, List<String> resources) {
        return Map.of("apiGroups", List.of(group), "apiVersions", List.of("*"), "resources", resources,
                "scope", "Namespaced", "operations", List.of("CREATE", "UPDATE", "DELETE"));
    }
}
