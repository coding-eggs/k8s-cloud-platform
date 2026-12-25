package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issuer;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.IssuerSetup;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.net.ssl.TrustManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证证书签发方的可用性与配置。 */
class CertificateIssuersTest {
    private static final String API = "/apis/cert-manager.io/v1/";
    private static final String LOCAL = API + "namespaces/app/issuers";
    private static final String GLOBAL = API + "clusterissuers";
    private static final String HELPERS = API + "namespaces/pki/issuers";
    private static final String ROOTS = API + "namespaces/pki/certificates";
    private static final String PKI = "/api/v1/namespaces/pki";
    private static final String SECRETS = PKI + "/secrets/";
    private static final IssuerSetup INIT = bootstrap(null);
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final PlatformTenantMapper tenants = mock();
    private final PlatformUserTenantMapper members = mock();
    private final CertificateIssuers issuers = new CertificateIssuers(
            new CertificateCaStorage(allocations, tenants, members, mock(K8sClusterMapper.class)), "pki");
    private KubernetesApiFixture api;

    @BeforeEach void setUp() throws IOException { api = new KubernetesApiFixture(); }
    @AfterEach void close() { api.close(); }

    @Test void listsBothScopesAndOnlyAllowsCurrentReadyIssuers() {
        Map<String, ?> local = issuer("Issuer", "local", Map.of("selfSigned", Map.of()), "False", "等待初始化", 2);
        Map<String, ?> global =
                issuer("ClusterIssuer", "global", Map.of("ca", Map.of("secretName", "ca")), "True", "可用", 2);
        api.get(LOCAL, list("Issuer", local));
        api.get(GLOBAL, list("ClusterIssuer", global));
        api.get(LOCAL + "/local", local);
        api.get(GLOBAL + "/global", global);
        assertThat(issuers.list(api.client, "c", "app").issuers()).containsExactly(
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
        when(allocations.selectByClusterAndNs("c", "app")).thenReturn(List.of(allocation("app")));
        Issuer result = issuers.create(api.client, INIT);
        assertThat(result.ready()).isFalse();
        assertThat(result.message()).isEqualTo("等待 CA Secret");
        assertThat((Object) posted(HELPERS).get("spec", "selfSigned")).isEqualTo(Map.of());
        GenericKubernetesResource root = posted(ROOTS);
        assertThat(root.getMetadata().getNamespace()).isEqualTo("pki");
        assertThat((Object) root.get("spec", "isCA")).isEqualTo(true);
        assertThat((Object) root.get("spec", "issuerRef", "kind")).isEqualTo("Issuer");
        assertThat((Object) root.get("spec", "issuerRef", "name")).isEqualTo("internal-selfsigned");
        assertThat((Object) root.get("spec", "privateKey", "rotationPolicy")).isEqualTo("Never");
        assertThat((Object) root.get("spec", "secretTemplate", "labels", "platform.coding/managed-by"))
                .isEqualTo("cert-manager");
        GenericKubernetesResource target = posted(GLOBAL);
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

    @Test void clusterConfirmationNeverAuthorizesLocalCaKeysOrAnUnboundClusterIssuer() {
        assignPki();
        when(allocations.selectByClusterAndNs("c", "app")).thenReturn(List.of(allocation("app")));
        String binding = currentBinding();
        for (String type : List.of("CA", "Bootstrap")) {
            IssuerSetup local = new IssuerSetup("c", "app", "Issuer", "internal", type, "root", binding);
            assertThatThrownBy(() -> issuers.create(api.client, local)).hasMessageContaining("已分配租户");
        }
        api.get(LOCAL + "/internal", issuer("Issuer", "internal",
                Map.of("ca", Map.of("secretName", "root")), "True", "可用", 2));
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Issuer", "internal"))
                .hasMessageContaining("已分配租户");
        api.get(GLOBAL + "/internal", issuer("ClusterIssuer", "internal",
                Map.of("ca", Map.of("secretName", "root")), "True", "可用", 2));
        assertThatThrownBy(this::requireInternal).isInstanceOf(CloudPlatformException.class);
        assertThat(api.posted(GLOBAL)).isNull();
    }

    @Test void bootstrapBindsAllThreeObjectsAndOnlyRetriesUnderTheSameAllocation() {
        PlatformTenantNamespace row = assignPki();
        String binding = currentBinding();
        api.get(ROOTS, list("Certificate"));
        api.post(HELPERS, issuer("Issuer", "internal-selfsigned", Map.of("selfSigned", Map.of()), "True", "就绪", 2));
        api.post(ROOTS, Map.of("apiVersion", "cert-manager.io/v1", "kind", "Certificate",
                "metadata", Map.of("name", "internal-root")));
        api.post(GLOBAL, issuer("ClusterIssuer", "internal", Map.of("ca", Map.of("secretName", "internal-root")),
                "False", "等待 CA Secret", 2));
        assertThatThrownBy(() -> issuers.create(api.client, INIT)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> issuers.create(api.client, bootstrap("stale"))).isInstanceOf(CloudPlatformException.class);
        assertThat(api.posted(HELPERS)).isNull();
        assertThat(api.posted(ROOTS)).isNull();
        assertThat(api.posted(GLOBAL)).isNull();

        IssuerSetup setup = bootstrap(binding);
        assertThat(issuers.create(api.client, setup).name()).isEqualTo("internal");
        for (String path : List.of(HELPERS, ROOTS, GLOBAL)) {
            assertThat(posted(path).getMetadata().getAnnotations()).containsEntry("platform.coding/ca-binding", binding);
        }
        // 先模拟仅引导资源创建成功，再模拟最后一个 ClusterIssuer 也已落库。
        api.get(HELPERS + "/internal-selfsigned", posted(HELPERS));
        api.get(ROOTS, list("Certificate", posted(ROOTS)));
        assertThat(issuers.create(api.client, setup).name()).isEqualTo("internal");
        row.setId("another-allocation");
        String changed = currentBinding();
        assertThat(changed).isNotEqualTo(binding);
        assertThatThrownBy(() -> issuers.create(api.client, bootstrap(changed))).hasMessageContaining("归属已变化");
        row.setId("allocation");
        publishReadyIssuer();
        api.forbid(ROOTS);
        assertThat(issuers.create(api.client, setup).ready()).isTrue();
        assertThat(requireInternal().ready()).isTrue();

        row.setId("another-allocation");
        assertThatThrownBy(() -> issuers.create(api.client, setup)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> issuers.create(api.client, bootstrap(changed))).hasMessageContaining("归属已变化");
        assertThatThrownBy(this::requireInternal).isInstanceOf(CloudPlatformException.class);
        assertThat(issuers.list(api.client, "c", "app").issuers()).singleElement()
                .satisfies(issuer -> assertThat(issuer.ready()).isFalse());
    }

    @Test void existingCaUsesLiveUidForLegacyAllocationAndRechecksMembersOnEveryUse() throws Exception {
        PlatformTenantNamespace row = assignPki();
        row.setNamespaceUid(null);
        String binding = currentBinding();
        api.get(SECRETS + "root", Map.of("kind", "Secret", "apiVersion", "v1", "metadata", Map.of("name", "root"),
                "data", Map.of("tls.key", "dGVzdA==", "tls.crt", publicRootCertificate())));
        api.post(GLOBAL, issuer("ClusterIssuer", "internal", Map.of("ca", Map.of("secretName", "root")),
                "True", "可用", 2));
        IssuerSetup unconfirmed = new IssuerSetup("c", "app", "ClusterIssuer", "internal", "CA", "root", null);
        assertThatThrownBy(() -> issuers.create(api.client, unconfirmed)).isInstanceOf(CloudPlatformException.class);
        assertThat(api.posted(GLOBAL)).isNull();
        IssuerSetup setup = new IssuerSetup("c", "app", "ClusterIssuer", "internal", "CA", "root", binding);
        assertThat(issuers.create(api.client, setup).ready()).isTrue();
        assertThat(posted(GLOBAL).getMetadata().getAnnotations()).containsEntry("platform.coding/ca-binding", binding);
        assertThat(api.posted(GLOBAL)).doesNotContain("tls.key", "tls.crt", "dGVzdA==");
        assertThat(api.posted(ROOTS)).isNull();
        publishReadyIssuer();
        assertThat(requireInternal().ready()).isTrue();
        when(members.hasNonAdminMember("t")).thenReturn(true);
        assertThatThrownBy(this::requireInternal).isInstanceOf(CloudPlatformException.class);
        when(members.hasNonAdminMember("t")).thenReturn(false);
        liveNamespace("rebuilt");
        assertThat(currentBinding()).isNotEqualTo(binding);
        assertThatThrownBy(this::requireInternal).isInstanceOf(CloudPlatformException.class);
        when(allocations.selectByClusterAndNs("c", "pki")).thenReturn(List.of());
        assertThatThrownBy(this::requireInternal).isInstanceOf(CloudPlatformException.class);
    }

    @Test void invalidAssignmentsBlockBothTheCatalogAndPreviouslyConfirmedCreation() {
        PlatformTenantNamespace row = assignPki();
        IssuerSetup setup = bootstrap(currentBinding());
        when(allocations.selectByClusterAndNs("c", "pki")).thenReturn(List.of(row, allocation("pki")));
        assertBlocked(setup);
        when(allocations.selectByClusterAndNs("c", "pki")).thenReturn(List.of(row));
        row.setLifecycle("RELEASING");
        assertBlocked(setup);
        row.setLifecycle("ACTIVE");
        row.setExpiresAt(1L);
        assertBlocked(setup);
        row.setExpiresAt(null);
        PlatformTenant tenant = tenants.selectByPrimaryKey("t");
        tenant.setStatus((byte) 0);
        assertBlocked(setup);
        tenant.setStatus((byte) 1);
        when(members.hasNonAdminMember("t")).thenReturn(true);
        assertBlocked(setup);
        when(members.hasNonAdminMember("t")).thenReturn(false);
        liveNamespace("rebuilt");
        assertBlocked(setup);
        api.get(PKI, Map.of("kind", "Namespace", "apiVersion", "v1",
                "metadata", Map.of("name", "pki", "uid", "uid-pki", "deletionTimestamp", "2026-01-01T00:00:00Z")));
        assertBlocked(setup);
        assertThat(api.posted(HELPERS)).isNull();
        assertThat(api.posted(ROOTS)).isNull();
        assertThat(api.posted(GLOBAL)).isNull();
    }

    @Test void existingCaRequiresValidCertificateAndDoesNotEchoSecretData() {
        IssuerSetup setup = new IssuerSetup("c", "app", "ClusterIssuer", "internal", "CA", "root", null);
        assertThatThrownBy(() -> issuers.create(api.client, setup)).hasMessageContaining("tls.key");
        api.get(SECRETS + "root", secret("root"));
        assertThatThrownBy(() -> issuers.create(api.client, setup)).hasMessageContaining("tls.crt 无效")
                .hasMessageNotContaining("invalid-secret-data");
        assertThat(api.posted(GLOBAL)).isNull();
    }

    @Test void rejectsUnknownKindsInvalidNamesAndMissingCrds() {
        assertThatThrownBy(() -> issuers.list(api.client, "c", "app")).hasMessageContaining("cert-manager");
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Custom", "x"))
                .hasMessageContaining("Issuer 或 ClusterIssuer");
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Issuer", "../secrets"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> issuers.requireReady(api.client, "c", "app", "Issuer", "missing"))
                .hasMessageContaining("不存在");
    }

    private static IssuerSetup bootstrap(String binding) {
        return new IssuerSetup("c", "app", "ClusterIssuer", "internal", "Bootstrap", null, binding);
    }

    private static PlatformTenantNamespace allocation(String ns) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("allocation");
        row.setClusterId("c");
        row.setNamespace(ns);
        row.setNamespaceUid("uid-" + ns);
        row.setTenantId("t");
        row.setLifecycle("ACTIVE");
        return row;
    }

    private PlatformTenantNamespace assignPki() {
        PlatformTenantNamespace row = allocation("pki");
        when(allocations.selectByClusterAndNs("c", "pki")).thenReturn(List.of(row));
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("t");
        tenant.setName("default");
        tenant.setStatus((byte) 1);
        when(tenants.selectByPrimaryKey("t")).thenReturn(tenant);
        liveNamespace(row.getNamespaceUid());
        api.get(LOCAL, list("Issuer"));
        api.get(GLOBAL, list("ClusterIssuer"));
        return row;
    }

    private void liveNamespace(String uid) {
        api.get(PKI, Map.of("kind", "Namespace", "apiVersion", "v1", "metadata", Map.of("name", "pki", "uid", uid)));
    }

    private String currentBinding() {
        ManagedTlsCertificate.CaStorage ca = issuers.list(api.client, "c", "app").clusterCa();
        assertThat(ca.blockedReason()).isNull();
        assertThat(ca.tenantName()).isEqualTo("default");
        assertThat(ca.binding()).isNotBlank();
        return ca.binding();
    }

    private void assertBlocked(IssuerSetup setup) {
        ManagedTlsCertificate.CaStorage ca = issuers.list(api.client, "c", "app").clusterCa();
        assertThat(ca.blockedReason()).isNotBlank();
        assertThat(ca.binding()).isNull();
        assertThatThrownBy(() -> issuers.create(api.client, setup)).hasMessageContaining(ca.blockedReason());
    }

    private void publishReadyIssuer() {
        GenericKubernetesResource target = posted(GLOBAL);
        target.setAdditionalProperty("status", Map.of("conditions", List.of(Map.of("type", "Ready", "status", "True"))));
        api.get(GLOBAL + "/internal", target);
        api.get(GLOBAL, list("ClusterIssuer", target));
    }

    private Issuer requireInternal() {
        return issuers.requireReady(api.client, "c", "app", "ClusterIssuer", "internal");
    }

    // 只从本机 JDK 信任库选一张当前有效的公开根证书。测试不需要持有任何真实私钥。
    private static String publicRootCertificate() throws Exception {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        for (TrustManager manager : factory.getTrustManagers()) {
            if (!(manager instanceof X509TrustManager x509)) {
                continue;
            }
            for (X509Certificate cert : x509.getAcceptedIssuers()) {
                boolean[] usage = cert.getKeyUsage();
                if (cert.getBasicConstraints() < 0 || (usage != null && !usage[5])) {
                    continue;
                }
                try {
                    cert.checkValidity();
                    return Base64.getEncoder().encodeToString(cert.getEncoded());
                } catch (CertificateException ignored) {
                    // 信任库可能还包含已过期的证书。
                }
            }
        }
        throw new AssertionError("JDK 信任库中没有可用的 CA 证书");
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

    @Test
    void protectLocalAndClusterSigningKeysWithoutReadingSecretData() {
        Map<String, Map<String, String>> ca = Map.of("ca", Map.of("secretName", "key"));
        api.get(LOCAL, list("Issuer", issuer("Issuer", "local", ca, "False", "pending", 1)));
        assertThatThrownBy(() -> issuers.requireNoSigningKey(api.client, "app")).hasMessageContaining("迁移");
        api.get(HELPERS, list("Issuer"));
        api.get(GLOBAL, list("ClusterIssuer", issuer("ClusterIssuer", "root", ca, "True", "ok", 1)));
        assertThatThrownBy(() -> issuers.requireNoSigningKey(api.client, "pki")).hasMessageContaining("迁移");
        api.get(LOCAL, list("Issuer"));
        api.get(API + "namespaces/app/certificates", list("Certificate",
                Map.of("spec", Map.of("isCA", false))));
        issuers.requireNoSigningKey(api.client, "app");
        api.get(GLOBAL, list("ClusterIssuer"));
        api.get(ROOTS, list("Certificate", Map.of("spec", Map.of("isCA", true))));
        assertThatThrownBy(() -> issuers.requireNoSigningKey(api.client, "pki")).hasMessageContaining("迁移");
    }

    @Test
    void membershipChecksOnlyConfiguredCaSpaceAndRejectsUnverifiableResources() {
        KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
        CertificateAllocationGuard guard = new CertificateAllocationGuard(issuers, allocations, clients);
        PlatformTenantNamespace user = new PlatformTenantNamespace();
        user.setClusterId("other");
        user.setNamespace("app");
        PlatformTenantNamespace pki = new PlatformTenantNamespace();
        pki.setClusterId("c");
        pki.setNamespace("pki");
        when(allocations.listByTenant("t")).thenReturn(List.of(user, pki));
        when(clients.getAdminClient("c")).thenReturn(api.client);
        api.forbid(GLOBAL);
        assertThatThrownBy(() -> guard.checkMembership("t")).hasMessageContaining("无法核对");
        Mockito.verify(clients, Mockito.never()).getAdminClient("other");
        api.absent(GLOBAL);
        guard.checkMembership("t");
    }
}
