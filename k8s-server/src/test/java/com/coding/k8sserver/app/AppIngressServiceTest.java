package com.coding.k8sserver.app;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.IngressListenerDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetRequestDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import com.coding.k8sserver.components.IngressListenerSetObjects;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.V1ApiextensionAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.ApiextensionsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证入口能力不可用时的发布结果。 */
@SuppressWarnings("unchecked")
class AppIngressServiceTest {

    private final KubernetesClient client = mock(KubernetesClient.class);
    private final Resource<GenericKubernetesResource> gateway = mock(Resource.class);
    private final Resource<GenericKubernetesResource> existing = mock(Resource.class);
    private final Resource<GenericKubernetesResource> applied = mock(Resource.class, RETURNS_SELF);
    private final Resource<Secret> target = mock(Resource.class);
    private final Resource<GenericKubernetesResource> grant = mock(Resource.class, RETURNS_SELF);
    private final NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList,
            Resource<GenericKubernetesResource>> grants = mock(NonNamespaceOperation.class);
    private final NonNamespaceOperation<Secret, SecretList, Resource<Secret>> platformSecrets = mock(NonNamespaceOperation.class);
    private AppIngressService service;

    @BeforeEach
    void setup() {
        KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
        when(clients.getAdminClient("c1")).thenReturn(client);
        service = new AppIngressService(clients);

        ApiextensionsAPIGroupDSL ext = mock(ApiextensionsAPIGroupDSL.class);
        V1ApiextensionAPIGroupDSL v1 = mock(V1ApiextensionAPIGroupDSL.class);
        NonNamespaceOperation<CustomResourceDefinition, CustomResourceDefinitionList, Resource<CustomResourceDefinition>>
                crds = mock(NonNamespaceOperation.class);
        Resource<CustomResourceDefinition> crd = mock(Resource.class);
        when(client.apiextensions()).thenReturn(ext);
        when(ext.v1()).thenReturn(v1);
        when(v1.customResourceDefinitions()).thenReturn(crds);
        when(crds.withName(IngressListenerSetObjects.CRD_NAME)).thenReturn(crd);
        when(crd.get()).thenReturn(new CustomResourceDefinition());

        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                gateways = mock(MixedOperation.class);
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                inNs = mock(NonNamespaceOperation.class);
        when(client.genericKubernetesResources(ExternalGatewayObjects.CRD)).thenReturn(gateways);
        when(gateways.inNamespace("istio-system")).thenReturn(inNs);
        when(inNs.withName("external-gateway")).thenReturn(gateway);
        when(gateway.get()).thenReturn(new GenericKubernetesResource());

        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                sets = mock(MixedOperation.class);
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                local = mock(NonNamespaceOperation.class);
        when(client.genericKubernetesResources(IngressListenerSetObjects.CRD)).thenReturn(sets);
        when(sets.inNamespace("demo")).thenReturn(local);
        when(local.withName("platform-ingress")).thenReturn(existing);
        when(local.resource(any(GenericKubernetesResource.class))).thenReturn(applied);

        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = mock(NonNamespaceOperation.class);
        Resource<Namespace> labelUpdate = mock(Resource.class, RETURNS_SELF);
        when(client.namespaces()).thenReturn(namespaces);
        when(namespaces.resource(any(Namespace.class))).thenReturn(labelUpdate);
        when(labelUpdate.serverSideApply()).thenReturn(new NamespaceBuilder().withNewMetadata()
                .withName("demo").withUid("demo-uid").endMetadata().build());
        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                grantApi = mock(MixedOperation.class);
        when(client.genericKubernetesResources(AppGatewayGrant.CRD)).thenReturn(grantApi);
        when(grantApi.inNamespace("istio-system")).thenReturn(grants);
        when(grants.withName("platform-ingress-tls.demo")).thenReturn(grant);
        when(grants.resource(any(GenericKubernetesResource.class))).thenReturn(grant);
        when(grant.create()).thenReturn(AppGatewayGrant.desired("demo", "demo-uid"));

        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock(MixedOperation.class);
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("istio-system")).thenReturn(platformSecrets);
        when(platformSecrets.withName("ackcp-cloud-tls")).thenReturn(target);
    }

    @Test
    void applyReportsUnsupportedWhenTheParentGatewayIsMissing() {
        // 父 Gateway 不存在时 SSA ListenerSet 也会成功，但永远不会被接受：要在 PRECHECK 就报出来（终审 I6）
        when(gateway.get()).thenReturn(null);

        boolean ok = service.apply(request());

        assertThat(ok).isFalse();
        verify(client, never()).namespaces();
    }

    // 仅含本地生成的测试公钥证书，用于验证平台域名、错误域名及 CA 证书。
    private static final String PLATFORM = """
            -----BEGIN CERTIFICATE-----
            MIIBQDCB56ADAgECAgELMAoGCCqGSM49BAMCMBQxEjAQBgNVBAMMCXRlc3Qtb25s
            eTAgFw0yMDAxMDEwMDAwMDBaGA8yMDk5MDEwMTAwMDAwMFowFDESMBAGA1UEAwwJ
            dGVzdC1vbmx5MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEQDJsPLeM0K/hlMJk
            Xy0n7xKb+QhySp+WIhtPEEUB++5BhCL8TgSWgCp+pIRPq5R3zFPCw02XR9zWfgiA
            6V78paMoMCYwFgYDVR0RBA8wDYILYWNrY3AuY2xvdWQwDAYDVR0TAQH/BAIwADAK
            BggqhkjOPQQDAgNIADBFAiA4d7clHv2zdWr8x2A1niUbEVyWNpALHnsT9j7MffdE
            zAIhANkBKKIdAVEwhX34C8CDxcFXngO2QmH2mOvwYxPmTKlx
            -----END CERTIFICATE-----
            """;
    private static final String LEAF = """
            -----BEGIN CERTIFICATE-----
            MIIBTjCB9KADAgECAgEKMAoGCCqGSM49BAMCMBIxEDAOBgNVBAMMB2V4YW1wbGUw
            IBcNMjAwMTAxMDAwMDAwWhgPMjA5OTAxMDEwMDAwMDBaMBIxEDAOBgNVBAMMB2V4
            YW1wbGUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARbgrH//BSTEmoF5pUk+wVZ
            1dSyZoueVL2rIewRtRglCKmpdyChC8EZpZd13fU7U9VbuCZKwmOjm7ZFDv2zP5dC
            ozkwNzAMBgNVHRMBAf8EAjAAMCcGA1UdEQQgMB6CDWFwaS5kZW1vLnRlc3SCDSou
            ZXhhbXBsZS5vcmcwCgYIKoZIzj0EAwIDSQAwRgIhALOIB11Dm3ANWDoiVUwR/vek
            PxdhepCyoCabYoAS7ZapAiEAktiDFAL+CfWJ6OkeYkLUSv7bvtd2XxqQMymld7Ln
            nI4=
            -----END CERTIFICATE-----
            """;
    private static final String CA = """
            -----BEGIN CERTIFICATE-----
            MIIBJzCBzqADAgECAgEKMAoGCCqGSM49BAMCMBIxEDAOBgNVBAMMB2V4YW1wbGUw
            IBcNMjAwMTAxMDAwMDAwWhgPMjA5OTAxMDEwMDAwMDBaMBIxEDAOBgNVBAMMB2V4
            YW1wbGUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQUC9iJvZ9kG2b43qQSFYzW
            c8ebIPbbc/Pol5XwCXnrbRfujmhEYoV7TZhoFtwJj28j+UdxEkyzOM9S1jGSlDz0
            oxMwETAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIQC8YSMnWZcx
            BNmznSKLptL7QxtKMQOGnzdUBZcyVwGy7AIgazkb6acEn7WdhRmWKgwdI+iYqUF8
            MWxMX2SCleNV+1g=
            -----END CERTIFICATE-----
            """;

    private static Secret tlsSecret(String pem) {
        return new SecretBuilder().withNewMetadata().withNamespace("istio-system").withName("ackcp-cloud-tls").endMetadata()
                .withType("kubernetes.io/tls")
                .withData(Map.of("tls.crt", Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII)),
                        "tls.key", "never-decode-or-return"))
                .build();
    }

    private static IngressListenerSetRequestDTO https() {
        IngressListenerSetRequestDTO request = request();
        IngressListenerDTO listener = request.getListeners().getFirst();
        listener.setName("p20001-https");
        listener.setProtocol("HTTPS");
        return request;
    }

    @Test
    void checksPlatformSecretBeforeCreatingAnyAuthorization() {
        when(target.get()).thenReturn(null, new SecretBuilder(tlsSecret(PLATFORM)).withType("Opaque").build(),
                tlsSecret("invalid"), tlsSecret(CA), tlsSecret(LEAF));
        for (String message : List.of("kubernetes.io/tls", "kubernetes.io/tls", "tls.crt", "CA", "DNS SAN")) {
            assertThatThrownBy(() -> service.apply(https())).hasMessageContaining(message)
                    .hasMessageContaining("istio-system/ackcp-cloud-tls")
                    .hasMessageNotContaining("never-decode-or-return");
        }
        verify(client, never()).namespaces();
        verify(grant, never()).create();
    }

    @Test
    void twoHttpsPortsReferenceOnePlatformCertificateWithOneScopedGrant() {
        IngressListenerSetRequestDTO request = https();
        IngressListenerDTO second = https().getListeners().getFirst();
        second.setPort(20002);
        second.setName("p20002-https");
        request.setListeners(List.of(request.getListeners().getFirst(), second));
        when(target.get()).thenReturn(tlsSecret(PLATFORM));
        assertThat(service.apply(request)).isTrue();
        verify(platformSecrets).withName("ackcp-cloud-tls");
        verify(target).get();
        ArgumentCaptor<GenericKubernetesResource> captured = ArgumentCaptor.forClass(GenericKubernetesResource.class);
        verify(grants).resource(captured.capture());
        GenericKubernetesResource actual = captured.getValue();
        assertThat(actual.getMetadata().getNamespace()).isEqualTo("istio-system");
        assertThat(actual.getMetadata().getOwnerReferences().getFirst().getUid()).isEqualTo("demo-uid");
        assertThat(actual.getAdditionalProperties().get("spec")).isEqualTo(Map.of(
                "from", List.of(Map.of("group", "gateway.networking.k8s.io", "kind", "ListenerSet", "namespace", "demo")),
                "to", List.of(Map.of("group", "", "kind", "Secret", "name", "ackcp-cloud-tls"))));
        InOrder order = Mockito.inOrder(grant, applied);
        order.verify(grant).create();
        order.verify(applied).serverSideApply();
    }

    @Test
    void keepsAnExistingGrantAndDoesNotReadKeysWhenOnlyAnotherServiceChanges() {
        when(existing.get()).thenReturn(IngressListenerSetObjects.build(https()));
        when(grant.get()).thenReturn(AppGatewayGrant.desired("demo", "demo-uid"));
        IngressListenerSetRequestDTO desired = https();
        IngressListenerDTO http = request().getListeners().getFirst();
        http.setName("p20002");
        http.setPort(20002);
        desired.setListeners(List.of(desired.getListeners().getFirst(), http));
        assertThat(service.apply(desired)).isTrue();
        verify(applied).serverSideApply();
        verify(client, never()).secrets();
        verify(grant, never()).create();
        verify(grant, never()).delete();
    }

    @Test
    void removesOnlyTheManagedGrantAfterSwitchingTheLastPortToHttp() {
        when(grant.get()).thenReturn(AppGatewayGrant.desired("demo", "demo-uid"));
        assertThat(service.apply(request())).isTrue();
        InOrder order = Mockito.inOrder(grant, applied);
        order.verify(applied).serverSideApply();
        order.verify(grant).lockResourceVersion();
        order.verify(grant).delete();
        verify(client, never()).secrets();
    }

    @Test
    void doesNotTakeOverOrRemoveAnUnrelatedGrant() {
        when(grant.get()).thenReturn(new GenericKubernetesResource());
        when(target.get()).thenReturn(tlsSecret(PLATFORM));
        assertThatThrownBy(() -> service.apply(https())).hasMessageContaining("ReferenceGrant");
        verify(applied, never()).serverSideApply();
        assertThat(service.apply(request())).isTrue();
        verify(grant, never()).delete();
        verify(grant, never()).create();
    }

    @Test
    void failedApplyRevokesTheNewGrant() {
        when(target.get()).thenReturn(tlsSecret(PLATFORM));
        when(applied.serverSideApply()).thenThrow(new IllegalStateException("apply failed"));
        assertThatThrownBy(() -> service.apply(https())).hasMessageContaining("apply failed");
        verify(grant).delete();
    }

    private static IngressListenerSetRequestDTO request() {
        IngressListenerDTO l = new IngressListenerDTO();
        l.setName("p20001");
        l.setPort(20001);
        l.setProtocol("HTTP");
        IngressListenerSetRequestDTO r = new IngressListenerSetRequestDTO();
        r.setClusterId("c1");
        r.setNamespace("demo");
        r.setName("platform-ingress");
        r.setParentNamespace("istio-system");
        r.setParentName("external-gateway");
        r.setNamespaceLabels(Map.of("ingress.platform.coding/ports", "true"));
        r.setListeners(List.of(l));
        return r;
    }

    private AppGatewayHttps.Settings configureCustomGateway() {
        AppGatewayHttps.Settings settings = new AppGatewayHttps.Settings("api.demo.test", "demo-tls");
        GenericKubernetesResource parent = ExternalGatewayObjects.buildWithSpecs("istio-system", "external-gateway",
                "external-gateway", List.of());
        ExternalGatewayObjects.setApplicationHttps(parent, settings);
        when(gateway.get()).thenReturn(parent);
        when(existing.get()).thenReturn(IngressListenerSetObjects.build(https()));
        when(platformSecrets.withName("demo-tls")).thenReturn(target);
        when(target.get()).thenReturn(new SecretBuilder(tlsSecret(LEAF)).editMetadata()
                .withName("demo-tls").endMetadata().build());
        when(grant.get()).thenReturn(AppGatewayGrant.desired("demo", "demo-uid"));
        return settings;
    }

    @Test
    void refreshesTheOwnedGrantAndReadsTheLiveGatewayForStatus() {
        AppGatewayHttps.Settings settings = configureCustomGateway();
        assertThat(service.apply(https())).isTrue();
        verify(target).get();
        verify(grant).update();
        verify(grant, never()).create();
        ArgumentCaptor<GenericKubernetesResource> capture = ArgumentCaptor.forClass(GenericKubernetesResource.class);
        verify(grants).resource(capture.capture());
        assertThat(capture.getValue().getAdditionalProperties().get("spec")).isEqualTo(
                AppGatewayGrant.desired("demo", "demo-uid", settings).getAdditionalProperties().get("spec"));
        assertThat(service.status("c1", "demo", "platform-ingress").getListeners().getFirst().getTlsSecret()).isNull();
        when(existing.get()).thenReturn(IngressListenerSetObjects.build(https(), settings));
        IngressListenerSetStatusDTO.Listener current =
                service.status("c1", "demo", "platform-ingress").getListeners().getFirst();
        assertThat(current.getHostname()).isEqualTo("api.demo.test");
        assertThat(current.getTlsSecret()).isEqualTo("demo-tls");
    }

    @Test
    void restoresPreviousGrantOnFailedCertificateSwitch() {
        AppGatewayHttps.Settings settings = configureCustomGateway();
        GenericKubernetesResource written = AppGatewayGrant.desired("demo", "demo-uid", settings);
        written.getMetadata().setResourceVersion("7");
        when(grant.update()).thenReturn(written);
        when(applied.serverSideApply()).thenThrow(new IllegalStateException("apply failed"));
        assertThatThrownBy(() -> service.apply(https())).hasMessageContaining("apply failed");
        verify(grant, Mockito.times(2)).lockResourceVersion();
        verify(grant, Mockito.times(2)).update();
        verify(grant, never()).delete();
        assertThat(written.getAdditionalProperties().get("spec")).isEqualTo(
                AppGatewayGrant.desired("demo", "demo-uid").getAdditionalProperties().get("spec"));
        assertThat(written.getMetadata().getResourceVersion()).isEqualTo("7");
    }
}
