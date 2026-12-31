package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issuer;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.IssuerSetup;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.CaStorage;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 管理 cert-manager 内置签发者。只创建新对象，根密钥由 cert-manager 自行生成和使用。 */
@Service
public class CertificateIssuers {
    private static final String MANAGED_BY = "platform.coding/managed-by";
    private static final String BOOTSTRAP = "platform.coding/bootstrap-ca";
    private static final ResourceDefinitionContext ISSUER = definition("Issuer", "issuers", true);
    private static final ResourceDefinitionContext CLUSTER = definition("ClusterIssuer", "clusterissuers", false);
    private static final ResourceDefinitionContext CERTIFICATE = definition("Certificate", "certificates", true);

    private static final String CA_BINDING = "platform.coding/ca-binding";
    private final CertificateCaStorage storage;
    private final String clusterResourceNamespace;

    public CertificateIssuers(CertificateCaStorage storage,
            @Value("${platform.certificates.cluster-resource-namespace:cert-manager}") String clusterResourceNamespace) {
        this.storage = storage;
        this.clusterResourceNamespace = clusterResourceNamespace;
    }

    /** 确定集群级签发方使用的资源命名空间。 */
    public String clusterResourceNamespace() {
        return clusterResourceNamespace;
    }

    /**
     * 可选签发方及其关联的 CA 信息。
     *
     * @param issuers 可用签发机构
     * @param clusterCa 集群证书颁发机构
     * @param localCaBlockedReason 本地 CA 不可用的原因
     */
    public record Catalog(List<Issuer> issuers, CaStorage clusterCa, String localCaBlockedReason) {}

    /**
     * 列出可用的证书签发方。
     *
     * @param client 访问目标集群的客户端
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public Catalog list(KubernetesClient client, String clusterId, String namespace) {
        CaStorage local = storage.inspect(client, clusterId, namespace, false);
        CaStorage cluster = storage.inspect(client, clusterId, clusterResourceNamespace, true);
        ArrayList<Issuer> result = new ArrayList<Issuer>();
        try {
            for (String kind : List.of("Issuer", "ClusterIssuer")) {
                CaStorage ca = "ClusterIssuer".equals(kind) ? cluster : local;
                for (GenericKubernetesResource resource : resources(client, namespace, kind).list().getItems()) {
                    Issuer issuer = describe(resource);
                    String reason = "CA".equals(issuer.type()) ? unavailable(ca, resource) : null;
                    result.add(reason == null ? issuer : new Issuer(kind, issuer.name(), issuer.type(), false, reason));
                }
            }
        } catch (KubernetesClientException e) {
            if (e.getCode() == 404) {
                throw invalid("请检查集群是否已安装 cert-manager 和 cert-manager.io/v1 签发者 CRD");
            }
            throw e;
        }
        return new Catalog(result, cluster, local.blockedReason());
    }

    /**
     * 检查签发方是否就绪。
     *
     * @param client 访问目标集群的客户端
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param kind 签发方类型，区分命名空间内的 Issuer 和集群级 ClusterIssuer
     * @param name 要检查就绪状态的签发方名称
     */
    public Issuer requireReady(KubernetesClient client, String clusterId, String namespace, String kind, String name) {
        CertificateRules.namespace(namespace);
        CertificateRules.name(name);
        GenericKubernetesResource current = resources(client, namespace, kind).withName(name).get();
        if (current == null) {
            throw invalid("签发者不存在，请重新选择");
        }
        Issuer issuer = describe(current);
        if ("CA".equals(issuer.type())) {
            // 按签发者类型确定 CA 凭据的存放空间，集群级签发者使用配置的集群资源空间。
            CaStorage ca =
                    storage.inspect(client, clusterId, secretNamespace(kind, namespace), "ClusterIssuer".equals(kind));
            String reason = unavailable(ca, current);
            if (reason != null) {
                throw invalid(reason);
            }
        }
        if (!issuer.ready()) {
            throw invalid("签发者尚未就绪，" + issuer.message());
        }
        return issuer;
    }

    /**
     * 创建命名空间或集群级签发者。使用已有 CA 或初始化根 CA 时，先锁定并复核密钥存储空间的归属。
     * 创建签发资源期间与空间分配、首次加入普通成员和管理员降级共用行锁。
     * 仅初始化根 CA 时允许复用归属、管理标记和根密钥引用均匹配的同名签发者。
     *
     * @param client 访问目标集群中签发者、证书和密钥的客户端
     * @param setup 签发者范围、名称、签发方式及确认过的 CA 归属信息
     * @return 新建或复用的签发者的当前状态
     * @throws CloudPlatformException 签发配置无效、CA 归属变化或已有资源冲突
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Issuer create(KubernetesClient client, IssuerSetup setup) {
        CertificateRules.namespace(setup.namespace());
        CertificateRules.name(setup.name());
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> issuers =
                resources(client, setup.namespace(), setup.kind());
        String ns = secretNamespace(setup.kind(), setup.namespace());
        String targetNs = "Issuer".equals(setup.kind()) ? ns : null;
        String name = setup.name();
        String bootstrap = null;
        String binding = null;
        if ("Bootstrap".equals(setup.type()) || "CA".equals(setup.type())) {
            // 创建或引用 CA 前按集群、租户的顺序加锁，租户由密钥存放空间的分配决定。
            storage.lockForCreation(setup.clusterId(), ns);
            // 重新检查密钥存放空间，并与请求确认的归属比对，防止沿用过期的分配信息。
            CaStorage ca = storage.inspect(client, setup.clusterId(), ns, targetNs == null);
            if (ca.blockedReason() != null) {
                throw invalid(ca.blockedReason());
            }
            if (!Objects.equals(ca.binding(), setup.caBinding())) {
                throw invalid("请刷新签发者列表，确认集群 CA 所在命名空间的当前归属。");
            }
            binding = ca.binding();
        }
        Map<String, ?> spec;
        GenericKubernetesResource current = issuers.withName(name).get();
        if ("Bootstrap".equals(setup.type())) {
            if (name.length() > 50) {
                throw invalid("初始化内部 CA 时名称不能超过 50 个字符");
            }
            bootstrap = (targetNs == null ? "cluster-" : "ns-") + name;
            String root = name + "-root";
            if (current != null) {
                requireOwned(current, bootstrap, binding);
                if (!root.equals(current.get("spec", "ca", "secretName"))) {
                    throw conflict(name);
                }
                return describe(current);
            }
            bootstrap(client, ns, name + "-selfsigned", root, bootstrap, binding);
            spec = Map.of("ca", Map.of("secretName", root));
        } else {
            if (current != null) {
                throw conflict(name);
            }
            if ("CA".equals(setup.type())) {
                checkCaSecret(client, ns, setup.secretName());
                spec = Map.of("ca", Map.of("secretName", setup.secretName()));
            } else if ("SelfSigned".equals(setup.type())) {
                spec = Map.of("selfSigned", Map.of());
            } else {
                throw invalid("请选择已有 CA、自签名或初始化内部 CA");
            }
        }
        GenericKubernetesResource resource = object(setup.kind(), targetNs, name, spec, bootstrap, binding);
        return describe(issuers.resource(resource).create());
    }

    // 始终使用本地 Issuer 引导根证书。三份资源可以连续提交，由 cert-manager 等待 Secret 就绪。
    // 发生部分失败时仅允许同一初始化流程继续，不对已有对象做 apply 或覆盖。
    private static void bootstrap(KubernetesClient client, String ns, String helper, String root, String owner, String binding) {
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> helpers =
                client.genericKubernetesResources(ISSUER).inNamespace(ns);
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> certificates =
                client.genericKubernetesResources(CERTIFICATE).inNamespace(ns);
        GenericKubernetesResource self = helpers.withName(helper).get();
        if (self != null) {
            requireOwned(self, owner, binding);
            if (self.get("spec", "selfSigned") == null) {
                throw conflict(helper);
            }
        }
        boolean existingRoot = false;
        for (GenericKubernetesResource cert : certificates.list().getItems()) {
            if (root.equals(cert.getMetadata().getName())) {
                requireOwned(cert, owner, binding);
                if (!Boolean.TRUE.equals(cert.get("spec", "isCA")) || !root.equals(cert.get("spec", "secretName"))
                        || !helper.equals(cert.get("spec", "issuerRef", "name"))
                        || !"Issuer".equals(cert.get("spec", "issuerRef", "kind"))) {
                    throw conflict(root);
                }
                existingRoot = true;
            } else if (root.equals(cert.get("spec", "secretName"))) {
                throw conflict(root);
            }
        }
        Secret secret = client.secrets().inNamespace(ns).withName(root).get();
        if (secret != null && (!existingRoot || !owner.equals(secret.getMetadata().getLabels().get(BOOTSTRAP))
                || !root.equals(secret.getMetadata().getAnnotations().get("cert-manager.io/certificate-name")))) {
            throw conflict(root);
        }
        if (self == null) {
            helpers.resource(object("Issuer", ns, helper, Map.of("selfSigned", Map.of()), owner, binding)).create();
        }
        if (!existingRoot) {
            // 根证书续期保持原密钥。更换信任根需要单独规划新旧 CA 并行的窗口。
            Map<String, Object> spec = Map.of("isCA", true, "commonName", root, "secretName", root,
                    "issuerRef", Map.of("kind", "Issuer", "name", helper, "group", "cert-manager.io"),
                    "secretTemplate", Map.of("labels", Map.of(MANAGED_BY, "cert-manager", BOOTSTRAP, owner)),
                    "duration", "87600h", "renewBefore", "2160h",
                    "privateKey", Map.of("algorithm", "RSA", "size", 3072, "rotationPolicy", "Never"));
            certificates.resource(object("Certificate", ns, root, spec, owner, binding)).create();
        }
    }

    private static void requireOwned(GenericKubernetesResource existing, String owner, String binding) {
        ObjectMeta meta = existing.getMetadata();
        if (!Objects.equals(binding, meta.getAnnotations().get(CA_BINDING))) {
            throw invalid("初始化 CA 时的命名空间归属已变化，请核对已有资源并使用新名称。");
        }
        if (meta.getDeletionTimestamp() != null || !owner.equals(meta.getLabels().get(BOOTSTRAP))
                || !"cert-manager".equals(meta.getLabels().get(MANAGED_BY))) {
            throw conflict(meta.getName());
        }
    }

    private String secretNamespace(String kind, String namespace) {
        return "ClusterIssuer".equals(kind) ? clusterResourceNamespace : namespace;
    }

    private static String unavailable(CaStorage ca, GenericKubernetesResource resource) {
        if (ca.blockedReason() != null) {
            return ca.blockedReason();
        }
        if (!Objects.equals(ca.binding(), resource.getMetadata().getAnnotations().get(CA_BINDING))) {
            return "集群 CA 所在命名空间的归属未经确认或已变化，请平台管理员核对后新建签发者。";
        }
        return null;
    }

    private static void checkCaSecret(KubernetesClient client, String ns, String name) {
        CertificateRules.name(name);
        Secret secret = client.secrets().inNamespace(ns).withName(name).get();
        if (secret == null || secret.getMetadata().getDeletionTimestamp() != null
                || secret.getData() == null || secret.getData().getOrDefault("tls.key", "").isBlank()
                || secret.getData().getOrDefault("tls.crt", "").isBlank()) {
            throw invalid("请确认 " + ns + " 中已有含 tls.crt 和 tls.key 的 CA Secret。首次搭建请选择「初始化内部根 CA」");
        }
        try {
            byte[] data = Base64.getDecoder().decode(secret.getData().get("tls.crt"));
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(data));
            cert.checkValidity();
            boolean[] usage = cert.getKeyUsage();
            if (cert.getBasicConstraints() < 0 || (usage != null && !usage[5])) {
                throw invalid("该 Secret 中的证书不能用于签发证书");
            }
        } catch (CertificateException | IllegalArgumentException e) {
            throw invalid("CA Secret 中的 tls.crt 无效或不在有效期内");
        }
    }

    /** 汇总签发方的配置与可用状态。 */
    private static Issuer describe(GenericKubernetesResource resource) {
        ObjectMeta meta = resource.getMetadata();
        String type = "未知";
        if (resource.get("spec") instanceof Map<?, ?> spec) {
            if (spec.containsKey("ca")) {
                type = "CA";
            }
            else if (spec.containsKey("selfSigned")) {
                type = "SelfSigned";
            }
            else if (spec.containsKey("acme")) {
                type = "ACME";
            }
            else if (spec.containsKey("vault")) {
                type = "Vault";
            }
            else if (spec.containsKey("venafi")) {
                type = "Venafi";
            }
        }
        boolean ready = false;
        String message = "等待 cert-manager 更新状态";
        if (meta.getDeletionTimestamp() != null) {
            message = "签发者正在删除";
        } else if (resource.get("status", "conditions") instanceof List<?> conditions) {
            for (Object item : conditions) {
                if (!(item instanceof Map<?, ?> c) || !"Ready".equals(c.get("type"))) {
                    continue;
                }
                if (c.get("observedGeneration") instanceof Number observed && meta.getGeneration() != null
                        && observed.longValue() != meta.getGeneration()) {
                    break;
                }
                ready = "True".equals(c.get("status"));
                message = Objects.toString(c.get("message"), Objects.toString(c.get("reason"), ready ? "已就绪" : "等待签发者就绪"));
                break;
            }
        }
        return new Issuer(resource.getKind(), meta.getName(), type, ready, message);
    }

    private static GenericKubernetesResource object(String kind, String ns, String name, Map<String, ?> spec, String owner, String binding) {
        ObjectMetaBuilder meta =
                new ObjectMetaBuilder().withName(name).withNamespace(ns).addToLabels(MANAGED_BY, "cert-manager");
        if (owner != null) {
            meta.addToLabels(BOOTSTRAP, owner);
        }
        if (binding != null) {
            meta.addToAnnotations(CA_BINDING, binding);
        }
        GenericKubernetesResource resource = new GenericKubernetesResource();
        resource.setKind(kind);
        resource.setApiVersion("cert-manager.io/v1");
        resource.setMetadata(meta.build());
        resource.setAdditionalProperty("spec", spec);
        return resource;
    }

    private static NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
    resources(KubernetesClient client, String ns, String kind) {
        if ("Issuer".equals(kind)) {
            return client.genericKubernetesResources(ISSUER).inNamespace(ns);
        }
        if ("ClusterIssuer".equals(kind)) {
            return client.genericKubernetesResources(CLUSTER);
        }
        throw invalid("签发者类型须为 Issuer 或 ClusterIssuer");
    }

    private static ResourceDefinitionContext definition(String kind, String plural, boolean namespaced) {
        return new ResourceDefinitionContext.Builder().withGroup("cert-manager.io").withVersion("v1")
                .withKind(kind).withPlural(plural).withNamespaced(namespaced).build();
    }

    private static CloudPlatformException conflict(String name) {
        return new CloudPlatformException(EnumResponseType.RESOURCE_EXIST, "名称 " + name + " 已被占用，不能覆盖已有对象");
    }

    /** 只检查 cert-manager 声明，不枚举或读取命名空间中的 Secret。 */
    void requireNoSigningKey(KubernetesClient client, String ns) {
        CertificateRules.namespace(ns);
        if (referencesCa(client, ns, ISSUER)
                || (clusterResourceNamespace.equals(ns) && referencesCa(client, null, CLUSTER))
                || referencesCa(client, ns, CERTIFICATE)) {
            throw invalid("命名空间 " + ns + " 存在 CA 签发密钥引用。请先迁移签发者和密钥，再变更归属或开放普通成员访问。");
        }
    }

    /**
     * 收集签发方和 CA 证书使用的签名 Secret 名称。
     *
     * @param client 访问目标集群的客户端
     * @param ns 签名 Secret 所在的命名空间，传入集群资源命名空间时还会检查 ClusterIssuer
     */
    public Set<String> signingKeys(KubernetesClient client, String ns) {
        CertificateRules.namespace(ns);
        HashSet<String> names = new HashSet<String>();
        collectSigningKeys(client, ns, ISSUER, names);
        if (clusterResourceNamespace.equals(ns)) {
            collectSigningKeys(client, null, CLUSTER, names);
        }
        collectSigningKeys(client, ns, CERTIFICATE, names);
        return names;
    }

    private boolean referencesCa(KubernetesClient client, String ns, ResourceDefinitionContext type) {
        return collectSigningKeys(client, ns, type, new HashSet<>());
    }

    /** 收集签发方引用的密钥。 */
    private boolean collectSigningKeys(KubernetesClient client, String ns, ResourceDefinitionContext type,
                                       Set<String> names) {
        try {
            MixedOperation<GenericKubernetesResource,
                    GenericKubernetesResourceList, Resource<GenericKubernetesResource>> resources =
                    client.genericKubernetesResources(type);
            GenericKubernetesResourceList result = ns == null ? resources.list() : resources.inNamespace(ns).list();
            if (result == null || result.getItems() == null || (result.getMetadata() != null
                    && result.getMetadata().getContinue() != null && !result.getMetadata().getContinue().isBlank())) {
                throw invalid("无法完整核对 CA 签发资源，请稍后重试");
            }
            boolean found = false;
            for (GenericKubernetesResource item : result.getItems()) {
                String name = item.get("spec", "ca", "secretName");
                if (name != null) {
                    names.add(name);
                }
                boolean ca = Boolean.TRUE.equals(item.get("spec", "isCA")) || (item.getMetadata() != null
                        && item.getMetadata().getLabels() != null && item.getMetadata().getLabels().containsKey(BOOTSTRAP));
                if (ca && item.get("spec", "secretName") instanceof String secret) {
                    names.add(secret);
                }
                found |= ca || name != null;
            }
            return found;
        } catch (KubernetesClientException ex) {
            // 仅把未找到资源映射为否定结果，保留与其他访问失败的区别。
            if (ex.getCode() == 404) {
                return false;
            }
            throw invalid("无法核对 CA 签发资源，请检查集群连接和 cert-manager 访问权限");
        }
    }
}
