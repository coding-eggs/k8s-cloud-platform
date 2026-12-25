package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppGatewayHttps;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.ReplaceDeletable;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.x509.X509V3CertificateGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import javax.security.auth.x500.X500Principal;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Map;

import static com.coding.common.models.app.AppGatewayHttps.DEFAULTS;
import static com.coding.common.models.app.AppGatewayHttps.SECRET_NAME;
import static com.coding.common.models.app.AppGatewayHttps.SECRET_NAMESPACE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证复用已有网关证书时的校验。 */
@SuppressWarnings("unchecked")
class IstioGatewayCertificateTest {
    private final KubernetesClient client = mock(KubernetesClient.class);
    private final NonNamespaceOperation<Secret, SecretList, Resource<Secret>> namespace = mock(NonNamespaceOperation.class);
    private final Resource<Secret> target = mock(Resource.class);
    private final Resource<Secret> write = mock(Resource.class);
    private final ReplaceDeletable<Secret> locked = mock(ReplaceDeletable.class);
    private static KeyPair pair;
    private static String crt;
    private static String pkcs1;
    private static String pkcs8;

    @BeforeAll
    static void generateEphemeralCertificate() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        pair = generator.generateKeyPair();
        crt = certificate(false, false, KeyPurposeId.id_kp_serverAuth);
        byte[] encoded = pair.getPrivate().getEncoded();
        pkcs8 = pem("PRIVATE KEY", encoded);
        pkcs1 = pem("RSA PRIVATE KEY", PrivateKeyInfo.getInstance(encoded).parsePrivateKey().toASN1Primitive().getEncoded());
    }

    private static String pem(String type, byte[] bytes) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(bytes)
                + "\n-----END " + type + "-----\n";
    }

    /** 只在内存中生成测试用证书，不读取真实的证书文件。 */
    @SuppressWarnings("deprecation")
    private static String certificate(boolean ca, boolean expired, KeyPurposeId usage) throws Exception {
        X509V3CertificateGenerator cert = new X509V3CertificateGenerator();
        X500Principal name = new X500Principal("CN=test-only");
        cert.setIssuerDN(name);
        cert.setSubjectDN(name);
        cert.setSerialNumber(BigInteger.ONE);
        cert.setNotBefore(Date.from(Instant.now().minusSeconds(86400)));
        cert.setNotAfter(Date.from(Instant.now().plusSeconds(expired ? -3600 : 86400)));
        cert.setPublicKey(pair.getPublic());
        cert.setSignatureAlgorithm("SHA256withRSA");
        cert.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        cert.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(usage));
        cert.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.dNSName, "ackcp.cloud"),
                new GeneralName(GeneralName.dNSName, "*.example.test")}));
        return pem("CERTIFICATE", cert.generate(pair.getPrivate()).getEncoded());
    }

    @BeforeEach
    void setup() {
        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock(MixedOperation.class);
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace(SECRET_NAMESPACE)).thenReturn(namespace);
        when(namespace.withName(SECRET_NAME)).thenReturn(target);
        when(namespace.resource(any(Secret.class))).thenReturn(write);
        when(write.lockResourceVersion()).thenReturn(locked);
    }

    @Test
    void reuseValidatesPublicCertificateAndNeverReadsOrWritesPrivateKeyMaterial() {
        AppGatewayHttps.Settings selected = new AppGatewayHttps.Settings("service.example.test", "external-tls");
        when(namespace.withName("external-tls")).thenReturn(target);
        Secret secret = TlsSecretObjects.build(SECRET_NAMESPACE, "external-tls", crt, pkcs8);
        secret.getData().put("tls.key", "not-base64-never-decode");
        when(target.get()).thenReturn(secret);
        IstioGatewayCertificate.configure(client, selected, " ", null);
        assertThatThrownBy(() -> IstioGatewayCertificate.verify(client,
                new AppGatewayHttps.Settings("a.b.example.test", "external-tls")))
                .hasMessageContaining("DNS SAN").hasMessageNotContaining("not-base64-never-decode");
        verify(namespace, never()).resource(any(Secret.class));
    }

    @Test
    void acceptsRsaPkcs1ChainAndUpdatesWithPkcs8UsingTheCurrentVersion() throws Exception {
        String chain = crt + certificate(true, false, KeyPurposeId.id_kp_serverAuth);
        IstioGatewayCertificate.configure(client, DEFAULTS, chain, pkcs1);
        ArgumentCaptor<Secret> captured = ArgumentCaptor.forClass(Secret.class);
        verify(namespace).resource(captured.capture());
        verify(write).create();
        Secret created = captured.getValue();
        assertThat(created.getMetadata().getNamespace()).isEqualTo("istio-system");
        assertThat(created.getMetadata().getName()).isEqualTo("ackcp-cloud-tls");
        assertThat(created.getType()).isEqualTo("kubernetes.io/tls");
        assertThat(created.getData().keySet()).containsExactlyInAnyOrder("tls.crt", "tls.key");
        Secret current = new SecretBuilder(created).editMetadata().withResourceVersion("42")
                .addToAnnotations("keep", "this").endMetadata().build();
        when(target.get()).thenReturn(current);
        IstioGatewayCertificate.configure(client, DEFAULTS, crt, pkcs8);
        verify(namespace, Mockito.times(2)).resource(captured.capture());
        Secret updated = captured.getValue();
        assertThat(updated.getMetadata().getResourceVersion()).isEqualTo("42");
        assertThat(updated.getMetadata().getAnnotations()).containsEntry("keep", "this");
        assertThat(updated.getData().get("tls.key").equals(created.getData().get("tls.key"))).isFalse();
        verify(write).lockResourceVersion();
        verify(locked).update();
    }

    @Test
    void rejectsExpiredCaClientOnlyAndMismatchedPrivateKeyBeforeWriting() throws Exception {
        String expired = certificate(false, true, KeyPurposeId.id_kp_serverAuth);
        String ca = certificate(true, false, KeyPurposeId.id_kp_serverAuth);
        String clientOnly = certificate(false, false, KeyPurposeId.id_kp_clientAuth);
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, expired, pkcs8))
                .hasMessageContaining("有效期");
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, ca, pkcs8))
                .hasMessageContaining("CA");
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, clientOnly, pkcs8))
                .hasMessageContaining("用途");
        String wrong = pem("PRIVATE KEY", KeyPairGenerator.getInstance("RSA").generateKeyPair().getPrivate().getEncoded());
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, crt, wrong))
                .hasMessageContaining("不匹配").hasMessageNotContaining("BEGIN PRIVATE KEY").hasNoCause();
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, crt + pkcs8, pkcs8))
                .hasMessageContaining("tls.crt").hasMessageNotContaining("BEGIN PRIVATE KEY");
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, crt, null))
                .hasMessageContaining("同时提供");
        verify(client, never()).secrets();
    }

    @Test
    void importCannotTakeOverExistingOrCertManagerSecrets() {
        AppGatewayHttps.Settings external = new AppGatewayHttps.Settings("ackcp.cloud", "other");
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, external, crt, pkcs8))
                .hasMessageContaining("专用");
        Secret unrelated = new SecretBuilder(TlsSecretObjects.build(SECRET_NAMESPACE, SECRET_NAME, crt, pkcs8))
                .editMetadata().withResourceVersion("1").endMetadata().build();
        Secret managed = new SecretBuilder(unrelated).editMetadata()
                .addToLabels("platform.coding/istio-gateway-tls", "true").endMetadata().build();
        Secret certManager = new SecretBuilder(managed).editMetadata()
                .addToAnnotations("cert-manager.io/certificate-name", "existing").endMetadata().build();
        when(target.get()).thenReturn(unrelated, certManager, new SecretBuilder(managed).withImmutable(true).build());
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, crt, pkcs8))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不能覆盖");
        }
        verify(namespace, never()).resource(any(Secret.class));
    }

    @Test
    void redactsKubernetesErrorsAndDoesNotRetryConflictingCreates() {
        when(write.create()).thenThrow(new KubernetesClientException("sensitive-pem", 409, null));
        assertThatThrownBy(() -> IstioGatewayCertificate.configure(client, DEFAULTS, crt, pkcs8))
                .hasMessageContaining("刷新").hasMessageNotContaining("sensitive-pem").hasNoCause();
        verify(write).create();
        verify(write, never()).lockResourceVersion();
        when(target.get()).thenThrow(new KubernetesClientException("sensitive-pem"));
        assertThatThrownBy(() -> IstioGatewayCertificate.verify(client, DEFAULTS))
                .hasMessageContaining("读取失败").hasMessageNotContaining("sensitive-pem").hasNoCause();
    }
}
