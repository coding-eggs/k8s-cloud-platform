package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.k8sserver.services.CertificateAccess.Scope;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 编排证书签发、续期、删除以及签发方和策略的维护。 */
@Service
@RequiredArgsConstructor
public class CertificateManagement {
    static final ResourceDefinitionContext CERT = new ResourceDefinitionContext.Builder()
            .withGroup("cert-manager.io").withVersion("v1").withKind("Certificate")
            .withPlural("certificates").withNamespaced(true).build();
    private static final String MANAGER = "platform.coding/managed-by";
    private static final String SOURCE = "platform.coding/certificate-source";
    private static final String OWNER = "platform.coding/certificate-namespace-uid";
    private final CertificateIssuers issuers;
    private final CertificatePolicy policies;

    /** 创建证书签发方。 */
    public Issuer createIssuer(Scope s, IssuerSetup setup) {
        if (s.tenant()) {
            throw invalid("只有平台管理员能创建签发者");
        }
        return issuers.create(s.client(), setup);
    }

    /** 保存证书使用策略。 */
    public void savePolicy(Scope s, Policy policy) {
        if (policy.enabled()) {
            CertificateRules.validate(policy);
            checkIssuer(s, policy.issuerKind(), policy.issuerName(), true);
        }
        policies.save(s, policy);
    }

    private void checkIssuer(Scope s, String kind, String name, boolean delegated) {
        ManagedTlsCertificate.Issuer issuer = issuers.requireReady(s.client(), s.cluster(), s.ns(), kind, name);
        if (delegated && ("SelfSigned".equals(issuer.type()) || "未知".equals(issuer.type()))) {
            throw invalid("请选择可供租户使用的 CA、ACME、Vault 或 Venafi 签发者");
        }
    }

    /** 读取证书信息。 */
    public View read(Scope s) {
        // 先读取当前签发授权，租户列表只保留策略指定的签发者。
        ManagedTlsCertificate.Policy grant = policies.read(s);
        CertificateIssuers.Catalog catalog = issuers.list(s.client(), s.cluster(), s.ns());
        List<ManagedTlsCertificate.Issuer> choices = catalog.issuers().stream()
                .filter(i -> !s.tenant() || grant != null && i.kind().equals(grant.issuerKind())
                        && i.name().equals(grant.issuerName())).toList();
        // 租户只能看到归属当前范围的证书，平台视图保留该空间的全部证书。
        List<GenericKubernetesResource> rows = list(s).stream().filter(c -> !s.tenant() || owned(s, c)).toList();
        // 只在服务端检查托管 Secret 的键，不把证书、私钥或整个 Secret 交给接口调用方。
        Map<String, Set<String>> keys = rows.stream().anyMatch(c -> owned(s, c)) ? managedTlsKeys(s) : new HashMap<>();
        List<ManagedTlsCertificate.Status> results = rows.stream().map(c -> status(s, c, keys.getOrDefault(c.get("spec","secretName"), Set.of())))
                .sorted(Comparator.comparing(Status::name)).toList();
        return new View(choices, results, grant, s.tenant() ? null : issuers.clusterResourceNamespace(),
                s.tenant() ? null : catalog.clusterCa(), s.tenant() ? null : catalog.localCaBlockedReason());
    }

    /** 只收集当前空间内未删除的托管 TLS Secret 的非空键名。 */
    private static Map<String, Set<String>> managedTlsKeys(Scope s) {
        Map<String, Set<String>> keys = new HashMap<>();
        for (Secret secret : s.client().secrets().inNamespace(s.ns()).withLabel(MANAGER, "cert-manager").list().getItems()) {
            if (!"kubernetes.io/tls".equals(secret.getType()) || secret.getMetadata().getDeletionTimestamp() != null
                    || secret.getData() == null) {
                continue;
            }
            Set<String> present = new HashSet<>();
            secret.getData().forEach((key, value) -> {
                if (value != null && !value.isBlank()) {
                    present.add(key);
                }
            });
            keys.put(secret.getMetadata().getName(), present);
        }
        return keys;
    }

    static List<GenericKubernetesResource> list(Scope s) {
        try {
            return s.client().genericKubernetesResources(CERT).inNamespace(s.ns()).list().getItems();
        } catch (KubernetesClientException e) {
            if (e.getCode() == 404) {
                throw invalid("请检查集群是否已安装 cert-manager.io/v1 Certificate CRD");
            }
            throw e;
        }
    }

    /** 提交证书签发请求。 */
    public Status issue(Scope s, Issue input, boolean update) {
        ManagedTlsCertificate.Issue request = CertificateRules.validate(input);
        if (s.tenant()) {
            // 租户申请须同时满足当前策略和集群准入检查，创建、更新走同一授权流程。
            policies.authorize(s, request);
        }
        // 校验签发者已就绪，租户委托签发还要排除自签和未知类型。
        checkIssuer(s, request.issuerKind(), request.issuerName(), s.tenant());
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> op =
                s.client().genericKubernetesResources(CERT).inNamespace(s.ns());
        if (update) {
            GenericKubernetesResource current =
                    // 使用请求中的资源版本核对线上证书，更新时沿用其目标 Secret。
                    editable(s, new Action(s.cluster(), s.ns(), request.name(), request.resourceVersion()));
            if (!request.secretName().equals(current.get("spec","secretName"))) {
                throw invalid("更新证书时不可更换目标 Secret");
            }
            current.setAdditionalProperty("spec", spec(request));
            return status(s, op.resource(current).lockResourceVersion().update(), Set.of());
        }
        for (GenericKubernetesResource other : list(s)) {
            if (request.name().equals(other.getMetadata().getName())) {
                throw invalid("同名 Certificate 已存在，请刷新列表");
            }
            if (request.secretName().equals(other.get("spec","secretName"))) {
                throw invalid("目标 Secret 已由其他 Certificate 使用");
            }
        }
        if (s.client().secrets().inNamespace(s.ns()).withName(request.secretName()).get() != null) {
            throw invalid("目标 Secret 已存在，请更换名称，平台不会覆盖已有证书");
        }
        // 创建时写入命名空间 UID，租户证书另记录当次分配标识。
        GenericKubernetesResource created = op.resource(certificate(s, request)).create();
        return status(s, created, Set.of());
    }

    static GenericKubernetesResource certificate(Scope s, Issue r) {
        ObjectMetaBuilder meta = new ObjectMetaBuilder().withName(r.name()).withNamespace(s.ns())
                .addToLabels(MANAGER, "cert-manager").addToLabels(SOURCE, s.tenant() ? "tenant" : "platform")
                .addToAnnotations(OWNER, s.uid());
        if (s.tenant()) {
            meta.addToAnnotations(CertificatePolicy.ALLOCATION, s.allocation());
        }
        GenericKubernetesResource cert = new GenericKubernetesResource();
        cert.setApiVersion("cert-manager.io/v1");
        cert.setKind("Certificate");
        cert.setMetadata(meta.build());
        cert.setAdditionalProperty("spec", spec(r));
        return cert;
    }

    private static Map<String,Object> spec(Issue r) {
        LinkedHashMap<String, Object> spec = new LinkedHashMap<String,Object>();
        spec.put("secretName", r.secretName());
        spec.put("secretTemplate", Map.of("labels", Map.of(MANAGER, "cert-manager")));
        spec.put("issuerRef", Map.of("group", "cert-manager.io", "kind", r.issuerKind(), "name", r.issuerName()));
        if (!r.dnsNames().isEmpty()) {
            spec.put("dnsNames", r.dnsNames());
        }
        if (!r.ipAddresses().isEmpty()) {
            spec.put("ipAddresses", r.ipAddresses());
        }
        spec.put("duration", r.durationDays() * 24 + "h");
        spec.put("renewBefore", r.renewBeforeDays() * 24 + "h");
        spec.put("privateKey", Map.of("algorithm", "RSA", "size", 2048, "encoding", "PKCS8",
                "rotationPolicy", r.rotateKey() ? "Always" : "Never"));
        spec.put("isCA", false);
        spec.put("usages", List.of("digital signature", "key encipherment", "server auth"));
        return spec;
    }

    static boolean tenantIssued(GenericKubernetesResource cert) {
        Map<String, String> labels = cert.getMetadata().getLabels();
        return labels != null && "tenant".equals(labels.get(SOURCE));
    }

    static boolean owned(Scope s, GenericKubernetesResource cert) {
        ObjectMeta meta = cert.getMetadata();
        if (meta.getAnnotations() == null || !s.uid().equals(meta.getAnnotations().get(OWNER))
                || meta.getLabels() == null || !"cert-manager".equals(meta.getLabels().get(MANAGER))
                || Boolean.TRUE.equals(cert.get("spec", "isCA"))) {
            return false;
        }
        String source = meta.getLabels().get(SOURCE);
        if ("platform".equals(source)) {
            return !s.tenant();
        }
        return tenantIssued(cert) && (!s.tenant() || s.allocation() != null &&
                s.allocation().equals(meta.getAnnotations().get(CertificatePolicy.ALLOCATION)));
    }

    private static GenericKubernetesResource editable(Scope s, Action action) {
        CertificateRules.name(action.name());
        GenericKubernetesResource live =
                s.client().genericKubernetesResources(CERT).inNamespace(s.ns()).withName(action.name()).get();
        if (live == null || !owned(s, live) || live.getMetadata().getDeletionTimestamp() != null) {
            throw invalid("证书不存在、只读或正在删除");
        }
        if (action.resourceVersion() == null || !action.resourceVersion().equals(live.getMetadata().getResourceVersion())) {
            throw invalid("证书状态已变化，请刷新后重试");
        }
        return live;
    }

    /** 删除指定证书。 */
    public void delete(Scope s, Action action) {
        GenericKubernetesResource cert = editable(s, action);
        // 使用核对过的证书版本提交删除，防止覆盖并发变更。
        s.client().genericKubernetesResources(CERT).inNamespace(s.ns()).resource(cert).lockResourceVersion().delete();
    }

    /** 发起证书续期。 */
    public Status renew(Scope s, Action action) {
        GenericKubernetesResource cert = editable(s, action);
        ManagedTlsCertificate.Status view = status(s, cert, Set.of());
        if (s.tenant()) {
            // 续期按证书当前配置还原申请参数，不能沿用签发时的历史授权。
            ManagedTlsCertificate.Issue request = CertificateRules.validate(new Issue(s.cluster(), s.ns(), view.name(), view.secretName(),
                    view.issuerKind(), view.issuerName(), view.dnsNames(), view.ipAddresses(), view.durationDays(),
                    view.renewBeforeDays(), view.rotateKey(), view.resourceVersion()));
            // 按现行策略检查续期请求，再用试运行确认集群准入保护已生效。
            policies.authorize(s, request);
        }
        // 在修改签发状态前重新检查当前签发者及租户可用范围。
        checkIssuer(s, view.issuerKind(), view.issuerName(), s.tenant());
        // 与 cmctl renew 一致，保留旧证书和其他 conditions，使用版本前置条件更新 status 子资源。
        Map<String,Object> old = cert.get("status");
        LinkedHashMap<String, Object> updated = new LinkedHashMap<String,Object>();
        if (old != null) {
            updated.putAll(old);
        }
        ArrayList<Map<String, Object>> conditions = new ArrayList<Map<String,Object>>();
        for (Map<String, Object> c : conditions(cert)) {
            if (!"Issuing".equals(c.get("type"))) {
                conditions.add(c);
            }
            else if ("True".equals(c.get("status"))) {
                throw invalid("证书正在签发，请勿重复提交");
            }
        }
        conditions.add(Map.of("type", "Issuing", "status", "True", "reason", "ManuallyTriggered",
                "message", "Certificate re-issuance manually triggered", "lastTransitionTime", Instant.now().toString(),
                "observedGeneration", cert.getMetadata().getGeneration()));
        updated.put("conditions", conditions);
        cert.setAdditionalProperty("status", updated);
        GenericKubernetesResource result = s.client().genericKubernetesResources(CERT).inNamespace(s.ns()).resource(cert)
                .lockResourceVersion().updateStatus();
        return status(s, result, Set.of());
    }

    private static List<Map<String,Object>> conditions(GenericKubernetesResource cert) {
        List<Map<String,Object>> items = cert.get("status", "conditions");
        return items == null ? List.of() : items;
    }

    // cert-manager 以 Go duration 返回时长，例如 2160h0m0s。非整天的外部证书不套用表单默认值。
    private static int days(String value) {
        if (value == null || !value.matches("[0-9]{1,8}h(0m(0s)?)?")) {
            return 0;
        }
        int hours = Integer.parseInt(value.substring(0, value.indexOf('h')));
        return hours % 24 == 0 ? hours / 24 : 0;
    }

    /** 从证书资源的实际状态提取签发进度。 */
    static Status status(Scope s, GenericKubernetesResource cert, Set<String> keys) {
        ObjectMeta meta = cert.getMetadata();
        boolean ready = false;
        String message = "等待 cert-manager 签发";
        for (Map<String, Object> c : conditions(cert)) {
            if (c.get("observedGeneration") instanceof Number g && meta.getGeneration() != null &&
                    g.longValue() != meta.getGeneration()) {
                continue;
            }
            if ("Issuing".equals(c.get("type")) && "True".equals(c.get("status"))) {
                ready = false;
                message = Objects.toString(c.get("message"), "正在签发");
                break;
            }
            if ("Ready".equals(c.get("type"))) {
                ready = "True".equals(c.get("status"));
                message = Objects.toString(c.get("message"), Objects.toString(c.get("reason"), ready ? "已就绪" : message));
            }
        }
        boolean managed = owned(s, cert);
        if (meta.getDeletionTimestamp() != null) {
            ready = false;
            message = "正在删除";
        } else if (ready && managed && !(keys.contains("tls.crt") && keys.contains("tls.key"))) {
            ready = false;
            message = "等待托管 TLS Secret 就绪";
        }
        List<String> dns = cert.get("spec","dnsNames"), ips = cert.get("spec","ipAddresses");
        return new Status(meta.getName(), cert.get("spec","secretName"),
                Objects.toString(cert.get("spec","issuerRef","kind"), "Issuer"), cert.get("spec","issuerRef","name"),
                dns == null ? List.of() : dns, ips == null ? List.of() : ips,
                days(cert.get("spec","duration")), days(cert.get("spec","renewBefore")),
                "Always".equals(cert.get("spec","privateKey","rotationPolicy")), meta.getResourceVersion(),
                ready, message, cert.get("status","notAfter"), cert.get("status","renewalTime"),
                keys.contains("ca.crt"), managed && meta.getDeletionTimestamp() == null);
    }
}
