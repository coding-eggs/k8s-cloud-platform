package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issuer;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.IssuerSetup;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CertificateIssuersTest {
    private static final String API = "/apis/cert-manager.io/v1/";
    private static final String LOCAL = API + "namespaces/app/issuers";
    private static final String GLOBAL = API + "clusterissuers";
    private static final String HELPERS = API + "namespaces/pki/issuers";
    private static final String ROOTS = API + "namespaces/pki/certificates";
    private static final String SECRETS = "/api/v1/namespaces/pki/secrets/";
    private static final IssuerSetup INIT = new IssuerSetup("c", "app", "ClusterIssuer", "internal", "Bootstrap", null);
    private final PlatformTenantMapper tenants = mock();
    private final CertificateIssuers issuers = new CertificateIssuers(tenants, "pki");
    private KubernetesApiFixture api;

    @BeforeEach void setUp() throws IOException { api = new KubernetesApiFixture(); }
    @AfterEach void close() { api.close(); }

    @Test void listsBothScopesAndOnlyAllowsCurrentReadyIssuers() {
        var local = issuer("Issuer", "local", Map.of("selfSigned", Map.of()), "False", "等待初始化", 2);
        var global = issuer("ClusterIssuer", "global", Map.of("ca", Map.of("secretName", "ca")), "True", "可用", 2);
        api.get(LOCAL, list("Issuer", local));
        api.get(GLOBAL, list("ClusterIssuer", global));
        api.get(LOCAL + "/local", local);
        api.get(GLOBAL + "/global", global);
        assertThat(issuers.list(api.client, "app")).containsExactly(
                new Issuer("Issuer", "local", "SelfSigned", false, "等待初始化"),
                new Issuer("ClusterIssuer", "global", "CA", true, "可用"));
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Issuer", "local"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("等待初始化");
        assertThat(issuers.requireReady(api.client, "c", "app", "ClusterIssuer", "global").ready()).isTrue();
        api.get(GLOBAL + "/global", issuer("ClusterIssuer", "global", Map.of("acme", Map.of()), "True", "过期状态", 1));
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "ClusterIssuer", "global"))
                .hasMessageContaining("等待 cert-manager");
    }

    @Test void clusterBootstrapUsesOnlyConfiguredNamespaceAndNeverPostsASecret() {
        api.get(ROOTS, list("Certificate"));
        api.post(HELPERS, issuer("Issuer", "internal-selfsigned", Map.of("selfSigned", Map.of()), "True", "就绪", 2));
        api.post(ROOTS, Map.of("apiVersion", "cert-manager.io/v1", "kind", "Certificate",
                "metadata", Map.of("name", "internal-root")));
        api.post(GLOBAL, issuer("ClusterIssuer", "internal", Map.of("ca", Map.of("secretName", "internal-root")),
                "False", "等待 CA Secret", 2));
        when(tenants.selectTenantIdByClusterAndNs("c", "app")).thenReturn("tenant");
        var result = issuers.create(api.client, INIT);
        assertThat(result.ready()).isFalse();
        assertThat(result.message()).isEqualTo("等待 CA Secret");
        assertThat((Object) posted(HELPERS).get("spec", "selfSigned")).isEqualTo(Map.of());
        var root = posted(ROOTS);
        assertThat(root.getMetadata().getNamespace()).isEqualTo("pki");
        assertThat((Object) root.get("spec", "isCA")).isEqualTo(true);
        assertThat((Object) root.get("spec", "issuerRef", "kind")).isEqualTo("Issuer");
        assertThat((Object) root.get("spec", "issuerRef", "name")).isEqualTo("internal-selfsigned");
        assertThat((Object) root.get("spec", "privateKey", "rotationPolicy")).isEqualTo("Never");
        assertThat((Object) root.get("spec", "secretTemplate", "labels", "platform.coding/managed-by"))
                .isEqualTo("cert-manager");
        var target = posted(GLOBAL);
        assertThat(target.getMetadata().getNamespace()).isNull();
        assertThat((Object) target.get("spec", "ca", "secretName")).isEqualTo("internal-root");
        assertThat(api.posted(SECRETS.substring(0, SECRETS.length() - 1))).isNull();

        api.get(GLOBAL + "/internal", target);
        api.forbid(ROOTS);
        assertThat(issuers.create(api.client, INIT).name()).isEqualTo("internal");
    }

    @Test void neverOverwritesExistingSecretOrAnotherCertificateTarget() {
        api.get(ROOTS, list("Certificate"));
        api.get(SECRETS + "internal-root", secret("internal-root"));
        assertThatThrownBy(() -> issuers.create(api.client, INIT)).hasMessageContaining("已被占用");
        api.get(ROOTS, list("Certificate", Map.of("kind", "Certificate", "apiVersion", "cert-manager.io/v1",
                "metadata", Map.of("name", "different"), "spec", Map.of("secretName", "internal-root"))));
        api.forbid(SECRETS + "internal-root");
        assertThatThrownBy(() -> issuers.create(api.client, INIT)).hasMessageContaining("已被占用");
        assertThat(api.posted(HELPERS)).isNull();
        assertThat(api.posted(ROOTS)).isNull();
    }

    @Test void bootstrapDoesNotAdoptAnExistingSelfSignedIssuer() {
        api.get(HELPERS + "/internal-selfsigned",
                issuer("Issuer", "internal-selfsigned", Map.of("selfSigned", Map.of()), "True", "外部", 2));
        assertThatThrownBy(() -> issuers.create(api.client, INIT)).hasMessageContaining("internal-selfsigned");
        assertThat(api.posted(ROOTS)).isNull();
    }

    @Test void refusesCaKeysInTenantNamespacesForBothScopesIncludingReassignment() {
        when(tenants.selectTenantIdByClusterAndNs("c", "pki")).thenReturn("tenant");
        when(tenants.selectTenantIdByClusterAndNs("c", "app")).thenReturn("tenant");
        assertThatThrownBy(() -> issuers.create(api.client, INIT)).hasMessageContaining("已分配租户");
        var local = new IssuerSetup("c", "app", "Issuer", "internal", "CA", "root");
        assertThatThrownBy(() -> issuers.create(api.client, local)).hasMessageContaining("已分配租户");
        api.get(GLOBAL + "/internal", issuer("ClusterIssuer", "internal",
                Map.of("ca", Map.of("secretName", "root")), "True", "可用", 2));
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "ClusterIssuer", "internal"))
                .hasMessageContaining("已分配租户");
        assertThat(api.posted(GLOBAL)).isNull();
    }

    @Test void existingCaRequiresValidCertificateAndDoesNotEchoSecretData() {
        var setup = new IssuerSetup("c", "app", "ClusterIssuer", "internal", "CA", "root");
        assertThatThrownBy(() -> issuers.create(api.client, setup)).hasMessageContaining("tls.key");
        api.get(SECRETS + "root", secret("root"));
        assertThatThrownBy(() -> issuers.create(api.client, setup)).hasMessageContaining("tls.crt 无效")
                .hasMessageNotContaining("invalid-secret-data");
        assertThat(api.posted(GLOBAL)).isNull();
    }

    @Test void rejectsUnknownKindsInvalidNamesAndMissingCrds() {
        assertThatThrownBy(() -> issuers.list(api.client, "app")).hasMessageContaining("cert-manager");
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Custom", "x"))
                .hasMessageContaining("Issuer 或 ClusterIssuer");
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Issuer", "../secrets"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Issuer", "missing"))
                .hasMessageContaining("不存在");
    }

    private GenericKubernetesResource posted(String path) {
        return new KubernetesSerialization().unmarshal(api.posted(path), GenericKubernetesResource.class);
    }

    private static Map<String, ?> list(String kind, Object... items) {
        return Map.of("kind", kind + "List", "apiVersion", "cert-manager.io/v1", "items", List.of(items));
    }

    private static Map<String, ?> issuer(String kind, String name, Map<String, ?> spec,
                                        String ready, String message, int observed) {
        return Map.of("kind", kind, "apiVersion", "cert-manager.io/v1", "spec", spec,
                "metadata", Map.of("name", name, "generation", 2),
                "status", Map.of("conditions", List.of(Map.of("type", "Ready", "status", ready,
                        "message", message, "observedGeneration", observed))));
    }

    private static Map<String, ?> secret(String name) {
        return Map.of("kind", "Secret", "apiVersion", "v1", "metadata", Map.of("name", name),
                "data", Map.of("tls.key", "invalid-secret-data", "tls.crt", "invalid-secret-data"));
    }
}
