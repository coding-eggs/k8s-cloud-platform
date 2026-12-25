package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.services.CertificateAccess.Scope;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证证书签发、维护与集群资源的对应。 */
class CertificateManagementTest {
    private static final String API = "/apis/cert-manager.io/v1/";
    private static final String CERTS = API + "namespaces/platform/certificates";
    private static final String SECRET = "/api/v1/namespaces/platform/secrets";
    private static final String CM = "/apis/admissionregistration.k8s.io/v1/validatingadmissionpolic";
    private static final String POLICY = CM + "ies";
    private static final String BINDING = CM + "ybindings";
    private static final String NAME = "/platform-certificates.uid";
    private static final Issue REQUEST = new Issue("c", "platform", "gpu", "gpu-tls", "ClusterIssuer", "ca",
            List.of("k8s-server.platform.svc"), List.of(), 90, 30, true, null);
    private static final Action ACTION = new Action("c", "platform", "gpu", "12");
    private static final Policy GRANT = new Policy("c", "platform", true, "ClusterIssuer", "ca",
            List.of("*.platform.svc"), List.of("192.0.2.10"), false, 90);
    private final KubernetesSerialization json = new KubernetesSerialization();
    private final CertificateIssuers issuers = mock();
    private final CertificatePolicy policies = new CertificatePolicy("cert-manager:cert-manager");
    private final CertificateManagement service = new CertificateManagement(issuers, policies);
    private KubernetesApiFixture api;
    private Scope admin, tenant;

    @BeforeEach void init() throws IOException {
        api = new KubernetesApiFixture();
        admin = new Scope(api.client, "c", "platform", "uid", "alloc", null);
        tenant = new Scope(api.client, "c", "platform", "uid", "alloc", "t");
        ManagedTlsCertificate.Issuer issuer = new Issuer("ClusterIssuer","ca","CA",true,"OK");
        when(issuers.requireReady(api.client,"c","platform","ClusterIssuer","ca")).thenReturn(issuer);
        when(issuers.list(api.client, "c", "platform")).thenReturn(new CertificateIssuers.Catalog(
                List.of(issuer, new Issuer("Issuer","other","CA",true,"")),
                new CaStorage("default", "managed-ca-binding", null), "仅可使用集群签发者"));
        list();
    }

    @AfterEach void close() { api.close(); }

    private void list(GenericKubernetesResource... items) {
        api.get(CERTS, Map.of("apiVersion","cert-manager.io/v1","kind","CertificateList","items",List.of(items)));
    }

    private GenericKubernetesResource live(Scope s) {
        GenericKubernetesResource cert = CertificateManagement.certificate(s, REQUEST);
        cert.getMetadata().setResourceVersion("12");
        cert.getMetadata().setGeneration(2L);
        return cert;
    }

    private GenericKubernetesResource posted(String path) {
        return json.unmarshal(api.posted(path), GenericKubernetesResource.class);
    }

    @Test void aBindingIsNotAuthorityToCreateAnIssuer() {
        ManagedTlsCertificate.IssuerSetup setup =
                new IssuerSetup("c", "platform", "ClusterIssuer", "internal", "Bootstrap", null, "managed-ca-binding");
        assertThatThrownBy(() -> service.createIssuer(tenant, setup)).hasMessageContaining("平台管理员");
        verify(issuers, never()).create(any(), any());
    }

    @Test void onlyCreatesLeafCertificateNeverPrivateKeyOrSecret() {
        api.post(CERTS, live(admin));
        ManagedTlsCertificate.Status result = service.issue(admin, REQUEST, false);
        assertThat(result.ready()).isFalse();
        assertThat(result.editable()).isTrue();
        assertThat(result.durationDays()).isEqualTo(90);
        assertThat(result.renewBeforeDays()).isEqualTo(30);
        assertThat(result.dnsNames()).containsExactly("k8s-server.platform.svc");
        assertThat(api.posted(CERTS)).contains("gpu-tls", "PKCS8", "Always", "server auth", "secretTemplate")
                .doesNotContain("tls.key", "client auth", "privateKeyData");
        assertThat(posted(CERTS).<Boolean>get("spec","isCA")).isFalse();
        assertThat(api.posted(SECRET)).isNull();
    }

    @Test void noOverwriteEvenWhenAnotherCertificateIsStillPending() {
        GenericKubernetesResource other = live(admin);
        other.getMetadata().setName("another");
        list(other);
        assertThatThrownBy(() -> service.issue(admin,REQUEST,false)).hasMessageContaining("其他 Certificate");
        list();
        api.get(SECRET + "/gpu-tls", Map.of("kind","Secret","apiVersion","v1","metadata",Map.of("name","gpu-tls")));
        assertThatThrownBy(() -> service.issue(admin,REQUEST,false)).hasMessageContaining("已存在");
        assertThat(api.posted(CERTS)).isNull();
    }

    @Test void requiresReadyAndCompleteManagedSecretWithoutReturningData() {
        GenericKubernetesResource cert = live(admin);
        cert.setAdditionalProperty("status", Map.of("conditions", List.of(Map.of("type","Ready","status","True",
                "observedGeneration",2)),"notAfter","2027-02-19T00:00:00Z","renewalTime","2027-01-20T00:00:00Z"));
        list(cert);
        api.get(SECRET, Map.of("kind","SecretList","apiVersion","v1","items",List.of()));
        assertThat(service.read(admin).certificates().getFirst().ready()).isFalse();
        Map<String, Object> secret = Map.of("apiVersion","v1","kind","Secret","metadata",Map.of("name","gpu-tls"),
                "type","kubernetes.io/tls","data",Map.of("tls.key","PRIVATE", "tls.crt","cert", "ca.crt","ca"));
        api.get(SECRET, Map.of("kind","SecretList","apiVersion","v1","items",List.of(secret)));
        ManagedTlsCertificate.Status status = service.read(admin).certificates().getFirst();
        assertThat(status.ready()).isTrue();
        assertThat(status.hasCa()).isTrue();
        assertThat(status.notAfter()).startsWith("2027-02");
        assertThat(status.renewalTime()).startsWith("2027-01");
        assertThat(status.toString()).doesNotContain("PRIVATE");
        cert.getMetadata().setGeneration(3L);
        list(cert);
        assertThat(service.read(admin).certificates().getFirst().ready()).isFalse();
    }

    @Test void preservesConditionsAndUpdatesOnlyStatusForRenewal() {
        GenericKubernetesResource cert = live(admin);
        cert.setAdditionalProperty("status", Map.of("conditions", List.of(Map.of("type","Ready","status","True"))));
        api.get(CERTS + "/gpu", cert);
        api.write("PUT", CERTS + "/gpu/status", 200, cert);
        service.renew(admin, ACTION);
        assertThat(api.written("PUT", CERTS + "/gpu/status")).contains("Issuing", "ManuallyTriggered", "Ready", "12");
        assertThat(api.written("DELETE", SECRET + "/gpu-tls")).isNull();
    }

    @Test void updateKeepsOwnershipAndUsesCurrentResourceVersion() {
        GenericKubernetesResource cert = live(admin);
        api.get(CERTS + "/gpu", cert);
        api.write("PUT", CERTS + "/gpu", 200, cert);
        ManagedTlsCertificate.Issue edit = new Issue("c","platform","gpu","gpu-tls","ClusterIssuer","ca",List.of("a.test"),
                List.of("192.0.2.10"),75,20,false,"12");
        service.issue(admin,edit,true);
        assertThat(api.written("PUT", CERTS + "/gpu")).contains("1800h", "480h", "Never", "a.test",
                "192.0.2.10","platform.coding/certificate-source", "gpu-tls");
    }

    @Test void rejectsForeignCaAndStaleMutations() {
        GenericKubernetesResource cert = live(admin);
        api.get(CERTS + "/gpu", cert);
        assertThatThrownBy(() -> service.delete(tenant, ACTION)).hasMessageContaining("只读");
        assertThatThrownBy(() -> service.renew(admin, new Action("c","platform","gpu","stale"))).hasMessageContaining("刷新");
        cert.setAdditionalProperty("spec",Map.of("isCA",true));
        api.get(CERTS + "/gpu", cert);
        assertThatThrownBy(() -> service.delete(admin, ACTION)).hasMessageContaining("只读");
        assertThat(api.written("DELETE", CERTS + "/gpu")).isNull();
    }

    @Test void updateCannotRetargetSecretAndDeleteOnlyTouchesCertificate() {
        GenericKubernetesResource cert = live(admin);
        api.get(CERTS + "/gpu", cert);
        ManagedTlsCertificate.Issue update = new Issue("c","platform","gpu","new-secret","ClusterIssuer","ca",List.of("a.test"),
                List.of(),90,30,true,"12");
        assertThatThrownBy(() -> service.issue(admin,update,true)).hasMessageContaining("更换");
        api.write("DELETE", CERTS + "/gpu", 200, cert);
        service.delete(admin, ACTION);
        assertThat(api.written("DELETE", CERTS + "/gpu")).isNotNull();
        assertThat(api.written("DELETE", SECRET + "/gpu-tls")).isNull();
    }

    private void grant() {
        Map<String, String> echo = Map.of("kind","Status","apiVersion","v1","status","Success");
        api.post(POLICY,echo);
        api.post(BINDING,echo);
        service.savePolicy(admin,GRANT);
        assertThat(api.posted(POLICY)).contains("kubernetes.io/metadata.name","certificaterequests",
                "system:serviceaccount:cert-manager:cert-manager","platform.coding/certificate-allocation",
                "certificates/status", "certificaterequests/approval");
        assertThat(api.posted(BINDING)).contains("Deny");
        api.get(POLICY + NAME, posted(POLICY));
        api.get(BINDING + NAME, posted(BINDING));
    }

    @Test void policyIsBoundToLiveAssignmentAndOnlyShowsItsOwnCertificates() {
        assertThatThrownBy(() -> service.issue(tenant,REQUEST,false)).hasMessageContaining("未授权");
        grant();
        list(live(admin),live(tenant));
        api.get(SECRET,Map.of("kind","SecretList","apiVersion","v1","items",List.of()));
        ManagedTlsCertificate.View result = service.read(tenant);
        assertThat(result.policy()).isEqualTo(GRANT);
        assertThat(result.clusterCa()).isNull();
        assertThat(result.localCaBlockedReason()).isNull();
        assertThat(result.clusterResourceNamespace()).isNull();
        assertThat(service.read(admin).clusterCa().binding()).isEqualTo("managed-ca-binding");
        assertThat(result.issuers()).extracting(Issuer::name).containsExactly("ca");
        assertThat(result.certificates()).hasSize(1);
        Scope other = new Scope(api.client,"c","platform","uid","different","t");
        assertThat(service.read(other).policy()).isNull();
        assertThat(service.read(other).certificates()).isEmpty();
        assertThatThrownBy(() -> service.delete(other,ACTION)).hasMessageContaining("只读");
    }

    @Test void tenantRequiresMatchingDryRunDenialAndCannotUseDriftedRules() {
        grant();
        api.write("DRY POST",CERTS,201,live(tenant));
        assertThatThrownBy(() -> service.issue(tenant,REQUEST,false)).hasMessageContaining("尚未生效");
        api.write("DRY POST",CERTS,403,Map.of("kind","Status","apiVersion","v1","code",403,"message","unrelated"));
        assertThatThrownBy(() -> service.issue(tenant,REQUEST,false)).isInstanceOf(KubernetesClientException.class);
        assertThat(api.posted(CERTS)).isNull();
        api.write("DRY POST",CERTS,403,Map.of("kind","Status","apiVersion","v1","code",403,
                "message","platform-certificates.uid Certificate writes require the platform certificate service"));
        api.post(CERTS,live(tenant));
        assertThat(service.issue(tenant,REQUEST,false).editable()).isTrue();
        GenericKubernetesResource binding = posted(BINDING);
        binding.setAdditionalProperty("spec",Map.of("validationActions", List.of("Warn")));
        api.get(BINDING + NAME, binding);
        assertThatThrownBy(() -> service.issue(tenant,REQUEST,false)).hasMessageContaining("不一致");
    }

    @Test void noWildcardEscapesOrUnapprovedAddresses() {
        for (String dns : List.of("*.platform.svc", "evilplatform.svc", "a.b.platform.svc", "platform.svc",
                "platform.svc.invalid", "bad_name", "a.*.platform.svc","https://example.org","192.0.2.10")) {
            ManagedTlsCertificate.Issue input =
                    new Issue("c","platform","gpu","gpu-tls","ClusterIssuer","ca",List.of(dns),List.of(),90,30,true,null);
            assertThatThrownBy(() -> CertificateRules.authorize(GRANT,CertificateRules.validate(input)))
                    .isInstanceOf(CloudPlatformException.class);
        }
        ManagedTlsCertificate.Issue ip =
                new Issue("c","platform","gpu","gpu-tls","ClusterIssuer","ca",List.of(),List.of("192.0.2.11"),90,10,true,null);
        assertThatThrownBy(() -> CertificateRules.authorize(GRANT,ip)).hasMessageContaining("IP");
        ManagedTlsCertificate.Issue tooLong =
                new Issue("c","platform","gpu","gpu-tls","ClusterIssuer","ca",List.of("a.platform.svc"),List.of(),91,30,true,null);
        assertThatThrownBy(() -> CertificateRules.authorize(GRANT,tooLong)).hasMessageContaining("上限");
    }
}
