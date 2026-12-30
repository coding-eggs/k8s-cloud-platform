package com.coding.k8sserver.components.install;

import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.name;

/** cert-manager 的签发、续期和 CA 注入依赖。所有命名空间的对象均需检查。 */
final class CertManagerUninstall {
    private static final String NS = "cert-manager";
    private static final String RELEASE = "platform-cert-manager";
    private static final String WEBHOOK = RELEASE + "-webhook";
    private static final String ADMISSION = "admissionregistration.k8s.io/v1";
    private static final Set<String> DEFINITIONS = Set.of("certificates.cert-manager.io",
            "certificaterequests.cert-manager.io", "issuers.cert-manager.io", "clusterissuers.cert-manager.io",
            "orders.acme.cert-manager.io", "challenges.acme.cert-manager.io");
    private static final Set<String> CONTROLLERS = Set.of("cainjector", "controller-issuers",
            "controller-clusterissuers", "controller-certificates", "controller-orders", "controller-challenges",
            "controller-ingress-shim", "controller-approve:cert-manager-io", "controller-certificatesigningrequests",
            "webhook:subjectaccessreviews");
    private static final Set<String> INJECTION = Set.of("cert-manager.io/inject-ca-from",
            "cert-manager.io/inject-ca-from-secret", "cert-manager.io/inject-apiserver-ca");

    private CertManagerUninstall() {
    }

    static void check(UninstallResources resources) {
        // 先确认控制器、Webhook 和六项保留定义都属于当前发布，避免豁免同名外部 Webhook。
        resources.verify(DEFINITIONS, CertManagerUninstall::allowed);
        resources.require("Deployment", NS, RELEASE);
        resources.require("Deployment", NS, RELEASE + "-cainjector");
        resources.require("Deployment", NS, WEBHOOK);
        resources.require("Service", NS, WEBHOOK);
        resources.require("MutatingWebhookConfiguration", "", WEBHOOK);
        resources.require("ValidatingWebhookConfiguration", "", WEBHOOK);
        // 暂时没有证书的签发者也代表存量配置，不能只看当前正在签发的请求。
        for (String crd : resources.definitions().keySet()) {
            if (!crd.endsWith(".cert-manager.io")) {
                continue;
            }
            JsonNode users = resources.instances(crd);
            if (!users.isEmpty()) {
                throw busy(resources.definitions().get(crd).at("/spec/names/kind").asString(), users.get(0));
            }
        }
        // Ingress 和可选的 Gateway 能触发后续签发，证书尚未创建时仍要拦截。
        checkRequests("Ingress", resources.list("networking.k8s.io/v1", "Ingress", "ingresses"));
        for (String gateway : List.of("gateways.gateway.networking.k8s.io", "gateways.networking.istio.io")) {
            if (resources.definitions().containsKey(gateway)) {
                checkRequests("Gateway", resources.instances(gateway));
            }
        }
        // Kubernetes 原生 CSR 可以直接指定 cert-manager 签发者。
        checkSigners(resources.list("certificates.k8s.io/v1", "CertificateSigningRequest", "certificatesigningrequests"));
        // CA 注入也可独立于 Certificate 存在，只有当前清单里的两个 Webhook 随本次发布移除。
        checkInjection(resources, "CustomResourceDefinition", resources.definitions().values());
        checkInjection(resources, "APIService", resources.list("apiregistration.k8s.io/v1", "APIService", "apiservices"));
        checkInjection(resources, "MutatingWebhookConfiguration", resources.list(ADMISSION,
                "MutatingWebhookConfiguration", "mutatingwebhookconfigurations"));
        checkInjection(resources, "ValidatingWebhookConfiguration", resources.list(ADMISSION,
                "ValidatingWebhookConfiguration", "validatingwebhookconfigurations"));
    }

    private static boolean allowed(UninstallObject object) {
        String name = object.name();
        return switch (object.kind()) {
            case "Deployment", "Service", "ServiceAccount" -> NS.equals(object.namespace())
                    && Set.of(RELEASE, RELEASE + "-cainjector", WEBHOOK).contains(name);
            case "MutatingWebhookConfiguration", "ValidatingWebhookConfiguration" -> WEBHOOK.equals(name);
            case "ClusterRole", "ClusterRoleBinding" -> allowedRole(object);
            case "Role", "RoleBinding" -> NS.equals(object.namespace()) && (WEBHOOK + ":dynamic-serving").equals(name)
                    || "kube-system".equals(object.namespace())
                    && Set.of(RELEASE + ":leaderelection", RELEASE + "-cainjector:leaderelection").contains(name);
            default -> false;
        };
    }

    private static boolean allowedRole(UninstallObject object) {
        if (!object.name().startsWith(RELEASE + "-")) {
            return false;
        }
        String suffix = object.name().substring(RELEASE.length() + 1);
        return CONTROLLERS.contains(suffix) || "ClusterRole".equals(object.kind())
                && Set.of("cluster-view", "view", "edit").contains(suffix);
    }

    private static void checkRequests(String kind, JsonNode resources) {
        for (JsonNode resource : resources) {
            JsonNode annotations = annotations(resource, kind);
            if (annotations.has("cert-manager.io/issuer") || annotations.has("cert-manager.io/cluster-issuer")
                    || annotations.has("cert-manager.io/issuer-kind") || annotations.has("cert-manager.io/issuer-group")
                    || "true".equalsIgnoreCase(annotations.path("kubernetes.io/tls-acme").asString(""))) {
                throw busy(kind, resource);
            }
        }
    }

    private static void checkSigners(JsonNode requests) {
        for (JsonNode csr : requests) {
            String signer = csr.at("/spec/signerName").asString("");
            if (signer.isBlank() || signer.startsWith("issuers.cert-manager.io/")
                    || signer.startsWith("clusterissuers.cert-manager.io/")) {
                throw busy("CertificateSigningRequest", csr);
            }
        }
    }

    private static void checkInjection(UninstallResources resources, String kind, Iterable<JsonNode> objects) {
        // 已查到的受管 Webhook 必须也出现在集群范围列表中，避免不完整的列表漏掉外部引用。
        Set<String> expected = new HashSet<>();
        if (kind.endsWith("WebhookConfiguration")) {
            expected.add(WEBHOOK);
        }
        for (JsonNode object : objects) {
            if (resources.contains(kind, object) && expected.remove(name(object))) {
                continue;
            }
            JsonNode annotations = annotations(object, kind);
            if (INJECTION.stream().anyMatch(annotations::has)
                    && !OtelUninstall.isRetainedConverter(resources, kind, object)) {
                throw busy(kind, object);
            }
        }
        if (!expected.isEmpty()) {
            throw invalid(kind);
        }
    }

    private static JsonNode annotations(JsonNode object, String kind) {
        JsonNode annotations = object.at("/metadata/annotations");
        if (!annotations.isMissingNode() && !annotations.isObject()) {
            throw invalid(kind);
        }
        return annotations;
    }
}
