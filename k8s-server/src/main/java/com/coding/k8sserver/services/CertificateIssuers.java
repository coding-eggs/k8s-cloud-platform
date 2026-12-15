package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issuer;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.IssuerSetup;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 管理 cert-manager 内置签发者。只创建新对象，根密钥由 cert-manager 自行生成和使用。 */
@Service
public class CertificateIssuers {
    private static final String MANAGED_BY = "platform.coding/managed-by";
    private static final String BOOTSTRAP = "platform.coding/bootstrap-ca";
    private static final ResourceDefinitionContext ISSUER = definition("Issuer", "issuers", true);
    private static final ResourceDefinitionContext CLUSTER = definition("ClusterIssuer", "clusterissuers", false);
    private static final ResourceDefinitionContext CERTIFICATE = definition("Certificate", "certificates", true);

    private final PlatformTenantMapper tenants;
    private final String clusterResourceNamespace;

    public CertificateIssuers(PlatformTenantMapper tenants,
            @Value("${platform.certificates.cluster-resource-namespace:cert-manager}") String clusterResourceNamespace) {
        this.tenants = tenants;
        this.clusterResourceNamespace = clusterResourceNamespace;
    }

    public String clusterResourceNamespace() {
        return clusterResourceNamespace;
    }

    public List<Issuer> list(KubernetesClient client, String namespace) {
        CertificateRules.namespace(namespace);
        var result = new ArrayList<Issuer>();
        try {
            for (String kind : List.of("Issuer", "ClusterIssuer")) {
                resources(client, namespace, kind).list().getItems().forEach(i -> result.add(describe(i)));
            }
        } catch (KubernetesClientException e) {
            if (e.getCode() == 404) throw invalid("请检查集群是否已安装 cert-manager 和 cert-manager.io/v1 签发者 CRD");
            throw e;
        }
        return result;
    }

    public Issuer requireReady(KubernetesClient client, String clusterId, String namespace, String kind, String name) {
        CertificateRules.namespace(namespace);
        CertificateRules.name(name);
        var current = resources(client, namespace, kind).withName(name).get();
        if (current == null) throw invalid("签发者不存在，请重新选择");
        var issuer = describe(current);
        if ("CA".equals(issuer.type())) {
            checkCaNamespace(clusterId, secretNamespace(kind, namespace));
        }
        if (!issuer.ready()) throw invalid("签发者尚未就绪，" + issuer.message());
        return issuer;
    }

    public Issuer create(KubernetesClient client, IssuerSetup setup) {
        CertificateRules.namespace(setup.namespace());
        CertificateRules.name(setup.name());
        var issuers = resources(client, setup.namespace(), setup.kind());
        String ns = secretNamespace(setup.kind(), setup.namespace());
        String targetNs = "Issuer".equals(setup.kind()) ? ns : null;
        String name = setup.name();
        String bootstrap = null;
        Map<String, ?> spec;
        var current = issuers.withName(name).get();
        if ("Bootstrap".equals(setup.type())) {
            if (name.length() > 50) throw invalid("初始化内部 CA 时名称不能超过 50 个字符");
            checkCaNamespace(setup.clusterId(), ns);
            bootstrap = (targetNs == null ? "cluster-" : "ns-") + name;
            String root = name + "-root";
            if (current != null) {
                requireOwned(current, bootstrap);
                if (!root.equals(current.get("spec", "ca", "secretName"))) throw conflict(name);
                return describe(current);
            }
            bootstrap(client, ns, name + "-selfsigned", root, bootstrap);
            spec = Map.of("ca", Map.of("secretName", root));
        } else {
            if (current != null) throw conflict(name);
            if ("CA".equals(setup.type())) {
                checkCaNamespace(setup.clusterId(), ns);
                checkCaSecret(client, ns, setup.secretName());
                spec = Map.of("ca", Map.of("secretName", setup.secretName()));
            } else if ("SelfSigned".equals(setup.type())) {
                spec = Map.of("selfSigned", Map.of());
            } else {
                throw invalid("请选择已有 CA、自签名或初始化内部 CA");
            }
        }
        var resource = object(setup.kind(), targetNs, name, spec, bootstrap);
        return describe(issuers.resource(resource).create());
    }

    // 始终使用本地 Issuer 引导根证书。三份资源可以连续提交，由 cert-manager 等待 Secret 就绪。
    // 发生部分失败时仅允许同一初始化流程继续，不对已有对象做 apply 或覆盖。
    private static void bootstrap(KubernetesClient client, String ns, String helper, String root, String owner) {
        var helpers = client.genericKubernetesResources(ISSUER).inNamespace(ns);
        var certificates = client.genericKubernetesResources(CERTIFICATE).inNamespace(ns);
        var self = helpers.withName(helper).get();
        if (self != null) {
            requireOwned(self, owner);
            if (self.get("spec", "selfSigned") == null) throw conflict(helper);
        }
        boolean existingRoot = false;
        for (var cert : certificates.list().getItems()) {
            if (root.equals(cert.getMetadata().getName())) {
                requireOwned(cert, owner);
                if (!Boolean.TRUE.equals(cert.get("spec", "isCA")) || !root.equals(cert.get("spec", "secretName"))
                        || !helper.equals(cert.get("spec", "issuerRef", "name"))
                        || !"Issuer".equals(cert.get("spec", "issuerRef", "kind"))) throw conflict(root);
                existingRoot = true;
            } else if (root.equals(cert.get("spec", "secretName"))) {
                throw conflict(root);
            }
        }
        var secret = client.secrets().inNamespace(ns).withName(root).get();
        if (secret != null && (!existingRoot || !owner.equals(secret.getMetadata().getLabels().get(BOOTSTRAP))
                || !root.equals(secret.getMetadata().getAnnotations().get("cert-manager.io/certificate-name")))) {
            throw conflict(root);
        }
        if (self == null) {
            helpers.resource(object("Issuer", ns, helper, Map.of("selfSigned", Map.of()), owner)).create();
        }
        if (!existingRoot) {
            // 根证书续期保持原密钥。更换信任根需要单独规划新旧 CA 并行的窗口。
            var spec = Map.of("isCA", true, "commonName", root, "secretName", root,
                    "issuerRef", Map.of("kind", "Issuer", "name", helper, "group", "cert-manager.io"),
                    "secretTemplate", Map.of("labels", Map.of(MANAGED_BY, "cert-manager", BOOTSTRAP, owner)),
                    "duration", "87600h", "renewBefore", "2160h",
                    "privateKey", Map.of("algorithm", "RSA", "size", 3072, "rotationPolicy", "Never"));
            certificates.resource(object("Certificate", ns, root, spec, owner)).create();
        }
    }

    private static void requireOwned(GenericKubernetesResource existing, String owner) {
        var meta = existing.getMetadata();
        if (meta.getDeletionTimestamp() != null || !owner.equals(meta.getLabels().get(BOOTSTRAP))
                || !"cert-manager".equals(meta.getLabels().get(MANAGED_BY))) throw conflict(meta.getName());
    }

    private String secretNamespace(String kind, String namespace) {
        return "ClusterIssuer".equals(kind) ? clusterResourceNamespace : namespace;
    }

    private void checkCaNamespace(String clusterId, String namespace) {
        CertificateRules.namespace(namespace);
        if (clusterId == null || clusterId.isBlank()) throw invalid("请选择集群");
        if (tenants.selectTenantIdByClusterAndNs(clusterId, namespace) != null) {
            throw invalid("命名空间 " + namespace + " 已分配租户，不能存放或引用 CA 签发密钥");
        }
    }

    private static void checkCaSecret(KubernetesClient client, String ns, String name) {
        CertificateRules.name(name);
        var secret = client.secrets().inNamespace(ns).withName(name).get();
        if (secret == null || secret.getMetadata().getDeletionTimestamp() != null
                || secret.getData() == null || secret.getData().getOrDefault("tls.key", "").isBlank()
                || secret.getData().getOrDefault("tls.crt", "").isBlank()) {
            throw invalid("请在 " + ns + " 中选择含 tls.crt 和 tls.key 的 CA Secret");
        }
        try {
            byte[] data = Base64.getDecoder().decode(secret.getData().get("tls.crt"));
            var cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(data));
            cert.checkValidity();
            var usage = cert.getKeyUsage();
            if (cert.getBasicConstraints() < 0 || (usage != null && !usage[5])) {
                throw invalid("该 Secret 中的证书不能用于签发证书");
            }
        } catch (CertificateException | IllegalArgumentException e) {
            throw invalid("CA Secret 中的 tls.crt 无效或不在有效期内");
        }
    }

    private static Issuer describe(GenericKubernetesResource resource) {
        var meta = resource.getMetadata();
        String type = "未知";
        if (resource.get("spec") instanceof Map<?, ?> spec) {
            if (spec.containsKey("ca")) type = "CA";
            else if (spec.containsKey("selfSigned")) type = "SelfSigned";
            else if (spec.containsKey("acme")) type = "ACME";
            else if (spec.containsKey("vault")) type = "Vault";
            else if (spec.containsKey("venafi")) type = "Venafi";
        }
        boolean ready = false;
        String message = "等待 cert-manager 更新状态";
        if (meta.getDeletionTimestamp() != null) {
            message = "签发者正在删除";
        } else if (resource.get("status", "conditions") instanceof List<?> conditions) {
            for (var item : conditions) {
                if (!(item instanceof Map<?, ?> c) || !"Ready".equals(c.get("type"))) continue;
                if (c.get("observedGeneration") instanceof Number observed && meta.getGeneration() != null
                        && observed.longValue() != meta.getGeneration()) break;
                ready = "True".equals(c.get("status"));
                message = Objects.toString(c.get("message"), Objects.toString(c.get("reason"), ready ? "已就绪" : "等待签发者就绪"));
                break;
            }
        }
        return new Issuer(resource.getKind(), meta.getName(), type, ready, message);
    }

    private static GenericKubernetesResource object(String kind, String ns, String name, Map<String, ?> spec, String owner) {
        var meta = new ObjectMetaBuilder().withName(name).withNamespace(ns).addToLabels(MANAGED_BY, "cert-manager");
        if (owner != null) meta.addToLabels(BOOTSTRAP, owner);
        var resource = new GenericKubernetesResource();
        resource.setKind(kind);
        resource.setApiVersion("cert-manager.io/v1");
        resource.setMetadata(meta.build());
        resource.setAdditionalProperty("spec", spec);
        return resource;
    }

    private static NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
    resources(KubernetesClient client, String ns, String kind) {
        if ("Issuer".equals(kind)) return client.genericKubernetesResources(ISSUER).inNamespace(ns);
        if ("ClusterIssuer".equals(kind)) return client.genericKubernetesResources(CLUSTER);
        throw invalid("签发者类型须为 Issuer 或 ClusterIssuer");
    }

    private static ResourceDefinitionContext definition(String kind, String plural, boolean namespaced) {
        return new ResourceDefinitionContext.Builder().withGroup("cert-manager.io").withVersion("v1")
                .withKind(kind).withPlural(plural).withNamespaced(namespaced).build();
    }

    private static CloudPlatformException conflict(String name) {
        return new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "名称 " + name + " 已被占用，不能覆盖已有对象");
    }
}
