package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issue;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.services.CertificateAccess.Scope;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.junit.jupiter.api.*;
import java.io.IOException;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证证书引用与挂载选项。 */
class CertificateReferencesTest {
    private static final String CERTS = "/apis/cert-manager.io/v1/namespaces/demo/certificates";
    private static final String SECRETS = "/api/v1/namespaces/demo/secrets";
    private final CertificateUsageService usage = mock();
    private final CertificateReferences refs = new CertificateReferences(usage);
    private KubernetesApiFixture admin, tenant;
    private Scope scope;

    @BeforeEach void setup() throws IOException {
        admin = new KubernetesApiFixture();
        tenant = new KubernetesApiFixture();
        scope = new Scope(admin.client, "c", "demo", "uid", "current", "t1");
    }

    @AfterEach void close() {
        tenant.close();
        admin.close();
    }

    private GenericKubernetesResource certificate(String name, String expiry) {
        GenericKubernetesResource cert = CertificateManagement.certificate(scope, new Issue("c", "demo", name, name + "-tls",
                "ClusterIssuer", "ca", List.of("demo.test"), List.of(), 90, 30, true, null));
        cert.setAdditionalProperty("status", Map.of("conditions", List.of(Map.of("type","Ready","status","True")),
                "notAfter",expiry,"renewalTime","2099-03-02T00:00:00Z"));
        return cert;
    }

    private Map<String,Object> secret(String name, String owner) {
        return Map.of("kind","Secret","apiVersion","v1","type","kubernetes.io/tls","metadata",Map.of(
                "namespace","demo","name",name + "-tls","annotations",Map.of("cert-manager.io/certificate-name",owner)),
                "data",Map.of("tls.crt","CERTIFICATE","tls.key","PRIVATEMATERIAL","ca.crt","CA"));
    }

    @Test void returnsOnlySameNamespaceLeafMetadataAndRequiresUsableSecret() {
        String later = "2099-04-01T00:00:00Z";
        GenericKubernetesResource root = certificate("root", later);
        root.setAdditionalProperty("spec",Map.of("secretName","root-tls","isCA",true));
        GenericKubernetesResource previous = certificate("old", later);
        previous.getMetadata().getAnnotations().put(CertificatePolicy.ALLOCATION,"previous");
        admin.get(CERTS, Map.of("apiVersion","cert-manager.io/v1","kind","CertificateList","items",List.of(
                root, previous, certificate("server",later), certificate("wrong",later),
                certificate("pending",later), certificate("expired","2021-01-01T00:00:00Z"))));
        tenant.get(SECRETS, Map.of("apiVersion","v1","kind","SecretList","items",List.of(secret("root","root"),
                secret("old","old"),secret("server","server"),secret("wrong","another"),secret("expired","expired"))));
        List<ManagedTlsCertificate.Mountable> options = refs.options(scope, tenant.client);
        assertThat(options).extracting(x -> x.name()).containsExactly("server","expired","pending","wrong");
        assertThat(options.getFirst().ready()).isTrue();
        assertThat(options.getFirst().hasCa()).isTrue();
        assertThat(options.getFirst().renewalTime()).isEqualTo("2099-03-02T00:00:00Z");
        assertThat(options.subList(1,4)).noneMatch(x -> x.ready());
        assertThat(options.toString()).doesNotContain("PRIVATEMATERIAL","CERTIFICATE");
    }

    @Test void resolvesTheStoredSecretNameAndRejectsAnotherAllocationBeforeLookingAtWorkloads() {
        GenericKubernetesResource cert = certificate("server","2099-04-01T00:00:00Z");
        admin.get(CERTS + "/server",cert);
        refs.usages(scope,tenant.client,"server");
        verify(usage).find(tenant.client,"demo",Set.of("server-tls"));
        cert.getMetadata().getAnnotations().put(CertificatePolicy.ALLOCATION,"previous");
        admin.get(CERTS + "/server",cert);
        assertThatThrownBy(() -> refs.usages(scope,tenant.client,"server")).isInstanceOf(CloudPlatformException.class);
        verifyNoMoreInteractions(usage);
    }
}
