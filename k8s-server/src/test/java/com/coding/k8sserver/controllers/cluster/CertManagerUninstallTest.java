package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.coding.k8sserver.controllers.cluster.UninstallFixture.ADMISSION;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.APPS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.CRDS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.metadata;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.object;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.path;

/** 证书资源、签发入口和 CA 注入覆盖所有命名空间。只豁免确认属于本次发布的 webhook。 */
class CertManagerUninstallTest {
    private static final String NS = "cert-manager";
    private static final String RELEASE = "platform-cert-manager";
    private static final String WEBHOOK = RELEASE + "-webhook";
    private static final String CERT = "cert-manager.io/v1";
    private static final String API = "apiregistration.k8s.io/v1";
    private static final String INGRESS = "networking.k8s.io/v1";
    private static final String CSR = "certificates.k8s.io/v1";
    private static final String DEPLOY = path(APPS, "namespaces/cert-manager/deployments/" + RELEASE);
    private UninstallFixture f;
    private Map<String, Object> controller;

    @BeforeEach
    void setup() throws IOException {
        f = new UninstallFixture(NS, new ComponentUninstallTarget(NS, RELEASE, NS, "v1.21.2"), NS);
        f.definition("cert-manager.io", "v1", "Certificate", "certificates", true, true);
        f.definition("cert-manager.io", "v1", "CertificateRequest", "certificaterequests", true, true);
        f.definition("cert-manager.io", "v1", "Issuer", "issuers", true, true);
        f.definition("cert-manager.io", "v1", "ClusterIssuer", "clusterissuers", false, true);
        f.definition("acme.cert-manager.io", "v1", "Order", "orders", true, true);
        f.definition("acme.cert-manager.io", "v1", "Challenge", "challenges", true, true);
        controller = f.owned(APPS, "Deployment", "deployments", NS, RELEASE, Map.of());
        f.owned(APPS, "Deployment", "deployments", NS, RELEASE + "-cainjector", Map.of());
        f.owned(APPS, "Deployment", "deployments", NS, WEBHOOK, Map.of());
        f.owned("v1", "Service", "services", NS, WEBHOOK, Map.of());
        for (String kind : List.of("ValidatingWebhookConfiguration", "MutatingWebhookConfiguration")) {
            String plural = kind.toLowerCase(Locale.ROOT) + "s";
            Map<String, Object> webhook = f.owned(ADMISSION, kind, plural, null, WEBHOOK, Map.of());
            metadata(webhook).put("annotations", Map.of("meta.helm.sh/release-name", RELEASE,
                    "meta.helm.sh/release-namespace", NS, "cert-manager.io/inject-ca-from-secret", NS + "/ca"));
            f.api.get(path(ADMISSION, plural + "/" + WEBHOOK), webhook);
            f.list(ADMISSION, kind, plural, List.of(webhook));
        }
        f.list(INGRESS, "Ingress", "ingresses", List.of());
        f.list(CSR, "CertificateSigningRequest", "certificatesigningrequests", List.of());
        f.list(API, "APIService", "apiservices", List.of());
        f.publish();
    }

    @AfterEach
    void tearDown() {
        f.close();
    }

    @Test
    void removesOnlyTheOperatorWhenOnlyItsOwnWebhooksUseCaInjection() {
        f.list(INGRESS, "Ingress", "ingresses", List.of(object(INGRESS, "Ingress", "tenant", "plain", Map.of())));
        f.list(CSR, "CertificateSigningRequest", "certificatesigningrequests", List.of(
                object(CSR, "CertificateSigningRequest", null, "node", Map.of("spec",
                        Map.of("signerName", "kubernetes.io/kube-apiserver-client-kubelet")))));
        f.removesOnce();
    }

    @ParameterizedTest
    @CsvSource({"Certificate,certificates", "CertificateRequest,certificaterequests", "Issuer,issuers",
            "ClusterIssuer,clusterissuers", "Order,orders", "Challenge,challenges"})
    void everyResourceIncludingAnUnusedIssuerBlocks(String kind, String plural) {
        String version = List.of("Order", "Challenge").contains(kind) ? "acme.cert-manager.io/v1" : CERT;
        String ns = "ClusterIssuer".equals(kind) ? null : "other";
        f.list(version, kind, plural, List.of(object(version, kind, ns, "busy", Map.of())));
        f.blocked(kind);
    }

    @ParameterizedTest
    @CsvSource({"networking.k8s.io/v1,Ingress,ingresses,cert-manager.io/cluster-issuer",
            "networking.k8s.io/v1,Ingress,ingresses,kubernetes.io/tls-acme",
            "gateway.networking.k8s.io/v1,Gateway,gateways,cert-manager.io/issuer",
            "apiregistration.k8s.io/v1,APIService,apiservices,cert-manager.io/inject-apiserver-ca",
            "admissionregistration.k8s.io/v1,ValidatingWebhookConfiguration,validatingwebhookconfigurations,cert-manager.io/inject-ca-from",
            "admissionregistration.k8s.io/v1,MutatingWebhookConfiguration,mutatingwebhookconfigurations,cert-manager.io/inject-ca-from-secret"})
    void referencesWithoutACertificateStillBlock(String version, String kind, String plural, String annotation) {
        if ("Gateway".equals(kind)) {
            f.definition("gateway.networking.k8s.io", "v1", "Gateway", "gateways", true, false);
        }
        String ns = List.of("Gateway", "Ingress").contains(kind) ? "tenant-b" : null;
        Map<String, Object> reference = object(version, kind, ns, "external", Map.of());
        metadata(reference).put("annotations", Map.of(annotation, "true"));
        f.list(version, kind, plural, List.of(reference));
        f.blocked(kind);
    }

    /** 连续卸载时只豁免已停用的原平台转换入口，不能豁免同名外部 CRD 或仍在使用的转换服务。 */
    @ParameterizedTest
    @ValueSource(strings = {"removed", "foreign", "extraSource", "changedService", "activeService", "release",
            "collector", "missingDefinition", "activeOperator", "forbidden"})
    void retainedOtelDefinitionsNeedAnUnambiguousInactiveConversionService(String change) {
        String namespace = "opentelemetry-operator-system";
        String release = "platform-otel-operator";
        String operator = release + "-opentelemetry-operator";
        String webhook = operator + "-webhook";
        String group = "opentelemetry.io";
        f.definition(group, "v1alpha1", "Instrumentation", "instrumentations", true, false);
        f.definition(group, "v1alpha1", "OpAMPBridge", "opampbridges", true, false);
        f.definition(group, "v1alpha1", "TargetAllocator", "targetallocators", true, false);
        f.definition(group, "v1beta1", "OpenTelemetryCollector", "opentelemetrycollectors", true, false);
        for (Map<String, Object> definition : f.definitions) {
            if (metadata(definition).get("name").toString().endsWith("." + group)) {
                metadata(definition).put("labels", Map.of("app.kubernetes.io/managed-by", "Helm"));
                metadata(definition).put("annotations", Map.of("meta.helm.sh/release-name", release,
                        "meta.helm.sh/release-namespace", namespace, UninstallFixture.KEEP, "keep"));
            }
        }
        Map<String, Object> definition = f.definitions.getLast();
        Map<String, String> annotations = new LinkedHashMap<>(Map.of("meta.helm.sh/release-name", release,
                "meta.helm.sh/release-namespace", namespace, UninstallFixture.KEEP, "keep",
                "cert-manager.io/inject-ca-from", namespace + "/" + operator + "-serving-cert"));
        metadata(definition).put("annotations", annotations);
        Map<String, Object> endpoint = Map.of("namespace", namespace, "name",
                "changedService".equals(change) ? "other" : webhook, "path", "/convert", "port", 443);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("group", group);
        spec.put("scope", "Namespaced");
        spec.put("names", Map.of("kind", "OpenTelemetryCollector", "plural", "opentelemetrycollectors"));
        spec.put("versions", List.of(Map.of("name", "v1beta1", "served", true, "storage", true)));
        spec.put("conversion", Map.of("strategy", "Webhook", "webhook",
                Map.of("clientConfig", Map.of("service", endpoint))));
        definition.put("spec", spec);
        String history = path("v1", "namespaces/" + namespace + "/secrets");
        f.api.get(history, Map.of("kind", "SecretList", "apiVersion", "v1", "items", List.of()));
        f.list("v1", "Service", "services", List.of());
        f.list(APPS, "Deployment", "deployments", List.of());
        switch (change) {
            case "foreign" -> annotations.put("meta.helm.sh/release-name", "other");
            case "extraSource" -> annotations.put("cert-manager.io/inject-ca-from-secret", "other/ca");
            case "activeService" -> f.list("v1", "Service", "services",
                    List.of(object("v1", "Service", namespace, webhook, Map.of())));
            case "activeOperator" -> f.list(APPS, "Deployment", "deployments",
                    List.of(object(APPS, "Deployment", namespace, operator, Map.of())));
            case "release" -> f.api.get(history, Map.of("kind", "SecretList", "apiVersion", "v1",
                    "items", List.of(object("v1", "Secret", namespace, "release", Map.of()))));
            case "collector" -> f.list(group + "/v1beta1", "OpenTelemetryCollector", "opentelemetrycollectors",
                    List.of(object(group + "/v1beta1", "OpenTelemetryCollector", "tenant", "other", Map.of())));
            case "missingDefinition" -> f.definitions.removeIf(row ->
                    ("targetallocators." + group).equals(metadata(row).get("name")));
            case "forbidden" -> f.api.forbid(history);
            default -> { }
        }
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        if ("removed".equals(change)) {
            f.removesOnce();
        } else {
            f.blocked("");
        }
    }

    @Test
    void checksCaInjectionOnOtherDefinitionsAndKubernetesSigners() {
        f.definition("example.test", "v1", "Custom", "customs", true, false);
        metadata(f.definitions.getLast()).put("annotations", Map.of("cert-manager.io/inject-ca-from", "other/cert"));
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.blocked("CustomResourceDefinition");
        metadata(f.definitions.getLast()).remove("annotations");
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.list(CSR, "CertificateSigningRequest", "certificatesigningrequests", List.of(
                object(CSR, "CertificateSigningRequest", null, "request", Map.of("spec",
                        Map.of("signerName", "issuers.cert-manager.io/tenant.issuer")))));
        f.blocked("CertificateSigningRequest");
    }

    @ParameterizedTest
    @ValueSource(strings = {"savedKeep", "liveKeep", "crdMissing", "unknownCrd", "history", "payload",
            "otherChart", "otherRelease", "uninstallHook", "namespace", "wrongScope", "wrongOwner",
            "duplicate", "deleted", "badVersion", "unmanaged", "forbidden", "missingList", "nextPage", "badItem",
            "missingWebhook", "keptController", "foreignRole", "inconsistentGroup", "emptyOwner", "extraIssuer"})
    void incompleteOrForeignInventoryCannotAuthorizeRemoval(String problem) {
        String certificates = path(CERT, "certificates");
        switch (problem) {
            case "savedKeep" -> metadata(f.manifest.getFirst()).remove("annotations");
            case "liveKeep" -> metadata(f.definitions.getFirst()).put("annotations", Map.of(
                    "meta.helm.sh/release-name", RELEASE, "meta.helm.sh/release-namespace", NS));
            case "crdMissing" -> f.definitions.removeFirst();
            case "unknownCrd" -> f.definition("other.test", "v1", "Extra", "extras", true, true);
            case "history" -> f.labels.put("platform.coding/cluster", "c2");
            case "payload" -> f.save("cHJpdmF0ZS1kYXRh");
            case "otherChart" -> f.release.put("chart", Map.of("metadata", Map.of("name", "other", "version", "1")));
            case "otherRelease" -> f.release.put("name", "other");
            case "uninstallHook" -> f.release.put("hooks", List.of(Map.of("events", List.of("pre-delete"))));
            case "namespace" -> f.owned("v1", "Namespace", "namespaces", null, NS, Map.of());
            case "wrongScope" -> f.owned("v1", "Service", "services", "other", "other", Map.of());
            case "wrongOwner" -> metadata(controller).remove("annotations");
            case "duplicate" -> f.manifest.add(f.manifest.getFirst());
            case "deleted" -> metadata(controller).put("deletionTimestamp", "2026-11-01T10:00:00Z");
            case "badVersion" -> metadata(controller).remove("resourceVersion");
            case "unmanaged" -> metadata(controller).remove("labels");
            case "forbidden" -> f.api.forbid(certificates);
            case "missingList" -> f.api.get(certificates, Map.of("apiVersion", CERT, "kind", "CertificateList"));
            case "nextPage" -> f.api.get(certificates, Map.of("apiVersion", CERT, "kind", "CertificateList",
                    "items", List.of(), "metadata", Map.of("continue", "private-token")));
            case "missingWebhook" -> f.list(ADMISSION, "ValidatingWebhookConfiguration",
                    "validatingwebhookconfigurations", List.of());
            case "keptController" -> metadata(f.manifest.getLast()).put("annotations", Map.of(UninstallFixture.KEEP, "keep"));
            case "foreignRole" -> f.owned("rbac.authorization.k8s.io/v1", "ClusterRole", "clusterroles", null,
                    RELEASE + "-custom-access", Map.of());
            case "inconsistentGroup" -> f.list(INGRESS, "Ingress", "ingresses",
                    List.of(object("other/v1", "Ingress", "other", "ing", Map.of())));
            case "emptyOwner" -> metadata(f.definitions.getFirst()).put("ownerReferences", Map.of());
            case "extraIssuer" -> {
                f.definition("cert-manager.io", "v1", "OtherIssuer", "otherissuers", true, false);
                f.list(CERT, "OtherIssuer", "otherissuers", List.of(
                        object(CERT, "OtherIssuer", "other", "issuer", Map.of())));
            }
            case "badItem" -> f.list(INGRESS, "Ingress", "ingresses", List.of(Map.of()));
            default -> throw new AssertionError(problem);
        }
        if (!"payload".equals(problem)) {
            f.publish();
        }
        f.api.get(DEPLOY, controller);
        f.api.get(CRDS, Map.of("apiVersion", UninstallFixture.CRD, "kind", "CustomResourceDefinitionList",
                "items", f.definitions));
        f.blocked("savedKeep".equals(problem) ? "升级" : "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"certificate", "revision", "recreated", "forbidden"})
    void finalCheckRepeatsAllReads(String scenario) {
        f.changesBeforeHelm(() -> {
            switch (scenario) {
                case "certificate" -> f.list(CERT, "Certificate", "certificates",
                        List.of(object(CERT, "Certificate", "another", "new-cert", Map.of())));
                case "revision" -> metadata(controller).put("resourceVersion", "2");
                case "recreated" -> metadata(controller).put("uid", "replaced");
                case "forbidden" -> f.api.forbid(CRDS);
                default -> throw new AssertionError(scenario);
            }
            f.api.get(DEPLOY, controller);
        });
    }
}
