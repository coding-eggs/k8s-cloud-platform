package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.ExtensionSourceDTO;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceList;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.ServiceResource;
import io.fabric8.kubernetes.api.model.ServiceListBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.*;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.V1AdmissionRegistrationAPIGroupDSL;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证两类准入 Webhook 的配置读取与信息边界。 */
class AdmissionWebhookOperationsTest {
    /** 读取两类 Webhook 配置时不主动访问回调地址，并核对返回信息的边界。 */
    @Test
    void readsBothTypesWithoutCallingURLsOrDisclosingSecrets() {
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        V1AdmissionRegistrationAPIGroupDSL api = client.admissionRegistration().v1();
        ValidatingWebhookConfiguration validating = Serialization.unmarshal("""
                metadata:
                  name: example-policy.ns-uid
                  ownerReferences:
                  - {apiVersion: v1, kind: Namespace, name: movie, uid: ns-uid}
                  labels: {app.kubernetes.io/managed-by: example-policy}
                  annotations: {note: sensitive}
                webhooks:
                - name: policy.example.org
                  clientConfig:
                    url: https://example.org:20030/sensitive?key=sensitive
                    caBundle: c2Vuc2l0aXZl
                  rules:
                  - operations: [CREATE]
                    apiGroups: [""]
                    apiVersions: [v1]
                    resources: [pods]
                  matchConditions:
                  - name: policy
                    expression: sensitive
                """, ValidatingWebhookConfiguration.class);
        MutatingWebhookConfiguration mutating = Serialization.unmarshal("""
                metadata:
                  name: admission-two
                  annotations:
                    meta.helm.sh/release-name: demo
                    meta.helm.sh/release-namespace: ops
                    ignored: sensitive
                  ownerReferences:
                  - {apiVersion: operator.tekton.dev/v1alpha1, kind: TektonConfig, name: config, controller: true}

                webhooks:
                - name: mutate.example.org
                  failurePolicy: Ignore
                  namespaceSelector: {matchLabels: {team: foo}}
                  clientConfig:
                    service: {namespace: ci, name: gone, path: /sensitive}
                """, MutatingWebhookConfiguration.class);
        when(api.validatingWebhookConfigurations().list()).thenReturn(
                new ValidatingWebhookConfigurationListBuilder().withItems(validating).build());
        when(api.mutatingWebhookConfigurations().list()).thenReturn(
                new MutatingWebhookConfigurationListBuilder().withItems(mutating).build());
        @SuppressWarnings("unchecked")
        NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> scoped = mock(NonNamespaceOperation.class);
        when(client.services().inNamespace("ci")).thenReturn(scoped);
        when(scoped.list()).thenReturn(new ServiceListBuilder().build());
        List<AdmissionWebhookDTO> result = new AdmissionWebhookOperations(client).list();
        assertThat(result).hasSize(2);
        assertThat(result.getFirst().target()).isEqualTo("https://example.org:20030");
        assertThat(result.getFirst().status()).isEqualTo("URL");
        assertThat(result.getFirst().failurePolicy()).isEqualTo("Fail");
        assertThat(result.getFirst().rules().getFirst().resources()).containsExactly("pods");
        assertThat(result.getLast().releaseName()).isEqualTo("demo");
        assertThat(result.getLast().releaseNamespace()).isEqualTo("ops");
        assertThat(result.getLast().controller()).isEqualTo("TektonConfig/config");
        assertThat(result.getLast().controllerGroup()).isEqualTo("operator.tekton.dev");
        assertThat(result.getLast().target()).isEqualTo("ci/gone:443");
        LabelSelector selector = Serialization.unmarshal(result.getLast().namespaceSelector(),
                LabelSelector.class);
        assertThat(selector.getMatchLabels()).containsEntry("team", "foo");
        assertThat(result.getLast().failurePolicy()).isEqualTo("Ignore");
        assertThat(result.getLast().status()).isEqualTo("MISSING_SERVICE");
        assertThat(Serialization.asJson(result)).doesNotContain("sensitive", "c2Vuc2l0aXZl");
        assertThat(WebhookBackends.origin("bad url /sensitive")).isEqualTo("—");
    }

    @Test
    void tektonOperandLabelIsOnlyAManagementHint() {
        ObjectMeta metadata = new ObjectMetaBuilder()
                .addToLabels("operator.tekton.dev/operand-name", "openshift-pipeline-as-code").build();
        ExtensionSourceDTO source = WebhookBackends.source(metadata);
        assertThat(source.managedBy()).isEqualTo("Tekton Operator");
        assertThat(source.controller()).isNull();
        assertThat(source.releaseName()).isNull();
    }

    @Test
    void serviceReleaseIsSeparateAndRestrictedToOwnershipMetadata() {
        Service service = new ServiceBuilder().withNewMetadata().withName("api").withNamespace("system")
                .addToAnnotations("meta.helm.sh/release-name", "controller")
                .addToAnnotations("meta.helm.sh/release-namespace", "ops")
                .addToAnnotations("private", "sensitive")
                .addToLabels("app.kubernetes.io/managed-by", "Helm")
                .addNewOwnerReference().withKind("Namespace").withName("system").withApiVersion("v1").endOwnerReference()
                .endMetadata().build();
        ExtensionSourceDTO source = WebhookBackends.source(service.getMetadata());
        assertThat(source.releaseName()).isEqualTo("controller");
        assertThat(source.releaseNamespace()).isEqualTo("ops");
        assertThat(source.controller()).isNull();
        assertThat(Serialization.asJson(source)).doesNotContain("sensitive");
    }

    @Test
    void checksServiceAndOnlyTheReferencedTcpEndpointPort() {
        Service svc = new ServiceBuilder().withNewSpec()
                .addNewPort().withName("https").withPort(443).endPort()
                .addNewPort().withName("http").withPort(80).endPort()
                .endSpec().build();
        Map<String, Service> services = Map.of("hook", svc);
        EndpointSlice slice = new EndpointSliceBuilder().addNewPort().withName("https").withPort(8443).endPort()
                .addNewEndpoint().withAddresses("10.0.1.2").withNewConditions().withReady(false)
                .endConditions().endEndpoint().build();
        WebhookBackends.Backends backends = new WebhookBackends.Backends(services, Map.of("hook", List.of(slice)));
        assertThat(backends.status("hook", 443)).isEqualTo("NO_ENDPOINT");
        slice.getEndpoints().getFirst().getConditions().setReady(true);
        assertThat(backends.status("hook", 443)).isEqualTo("READY_ENDPOINT");
        assertThat(backends.status("hook", 80)).isEqualTo("NO_ENDPOINT");
        assertThat(backends.status("hook", 8080)).isEqualTo("MISSING_PORT");
        assertThat(backends.status("other", 443)).isEqualTo("MISSING_SERVICE");
        assertThat(new WebhookBackends.Backends(services, null).status("hook", 443)).isEqualTo("UNKNOWN");
        assertThat(new WebhookBackends.Backends(null, null).status("hook", 443)).isEqualTo("UNKNOWN");
        svc.getSpec().setType("ExternalName");
        assertThat(backends.status("hook", 443)).isEqualTo("EXTERNAL_NAME");
    }
}
