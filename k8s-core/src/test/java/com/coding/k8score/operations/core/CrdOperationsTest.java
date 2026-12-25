package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.CrdDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.ListMetaBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证资源定义分页读取与实例查询的分离。 */
class CrdOperationsTest {
    private static final String NAME = "widgets.example.org";

    private static CustomResourceDefinition definition() {
        return Serialization.unmarshal("""
                apiVersion: apiextensions.k8s.io/v1
                kind: CustomResourceDefinition
                metadata:
                  name: widgets.example.org
                  annotations:
                    meta.helm.sh/release-name: widget
                    meta.helm.sh/release-namespace: system
                spec:
                  group: example.org
                  names: {kind: Widget, plural: widgets}
                  scope: Namespaced
                  versions:
                  - {name: v1beta1, served: true, storage: false}
                  - {name: v1, served: true, storage: true}
                  conversion:
                    strategy: Webhook
                    webhook:
                      clientConfig:
                        url: https://example.org:8443/hidden
                        caBundle: aGlkZGVu
                status:
                  conditions:
                  - {type: Established, status: "True"}
                  storedVersions: [v1beta1, v1]
                """, CustomResourceDefinition.class);
    }

    @Test
    void followsDefinitionPagesWithoutListingInstances() {
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        NonNamespaceOperation<CustomResourceDefinition,
                CustomResourceDefinitionList, Resource<CustomResourceDefinition>> api =
                client.apiextensions().v1().customResourceDefinitions();
        CustomResourceDefinition first = definition();
        CustomResourceDefinition second = definition();
        second.getMetadata().setName("extras.example.org");
        CustomResourceDefinitionList firstPage = new CustomResourceDefinitionListBuilder().withItems(first).build();
        firstPage.setMetadata(new ListMetaBuilder().withContinue("next").build());
        when(api.list(50, null)).thenReturn(firstPage);
        when(api.list(50, "next")).thenReturn(new CustomResourceDefinitionListBuilder()
                .withItems(second).build());
        assertThat(new CrdOperations(client).list()).extracting(CrdDTO::name)
                .containsExactly(NAME, "extras.example.org");
        verify(client, never()).genericKubernetesResources(any(ResourceDefinitionContext.class));
    }

    @Test
    void identifiesReleaseAndOnlyExposesUrlOrigin() {
        CustomResourceDefinition crd = definition();
        CrdDTO row = CrdOperations.describe(crd, new WebhookBackends(mock(KubernetesClient.class), Map.of()));
        assertThat(row.conversionTarget()).isEqualTo("https://example.org:8443");
        assertThat(row.conversionStatus()).isEqualTo("URL");
        assertThat(row.releaseName()).isEqualTo("widget");
        assertThat(row.releaseNamespace()).isEqualTo("system");
        assertThat(row.state()).isEqualTo("ESTABLISHED");
        assertThat(row.storedVersions()).containsExactly("v1beta1", "v1");
        assertThat(row.storageVersion()).isEqualTo("v1");
        assertThat(CrdYaml.render(crd)).contains("widgets.example.org").doesNotContain("hidden", "aGlkZGVu");
        crd.getMetadata().setDeletionTimestamp("2026-01-01T00:00:00Z");
        crd.getSpec().setConversion(null);
        assertThat(CrdOperations.describe(crd, null).state()).isEqualTo("TERMINATING");
    }

    @Test
    void rejectsInvalidPathsAndScopeAndUsesOnlyServedVersions() {
        CustomResourceDefinition crd = definition();
        for (String bad : List.of("", "..", "abc/../secrets", "foo%2fbar", "?watch=true", "a..b")) {
            assertThatThrownBy(() -> CrdOperations.checked(bad)).isInstanceOf(CloudPlatformException.class);
        }
        assertThatThrownBy(() -> CrdOperations.context(crd, null, true)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> CrdOperations.context(crd, "bad.ns", false)).isInstanceOf(CloudPlatformException.class);
        assertThat(CrdOperations.context(crd, "foo", true).getVersion()).isEqualTo("v1");
        crd.getSpec().setScope("Cluster");
        assertThatThrownBy(() -> CrdOperations.context(crd, "foo", false)).isInstanceOf(CloudPlatformException.class);
        crd.getSpec().getVersions().getLast().setServed(false);
        assertThat(CrdOperations.context(crd, null, true).getVersion()).isEqualTo("v1beta1");
        crd.getSpec().getVersions().getFirst().setServed(false);
        assertThatThrownBy(() -> CrdOperations.context(crd, null, true)).isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void redactsNestedContentWithoutChangingTheResource() {
        GenericKubernetesResource item = Serialization.unmarshal("""
                apiVersion: example.org/v1
                kind: Widget
                metadata:
                  name: one
                  annotations: {original: hidden}
                spec:
                  replicas: 3
                  auth: [{password: hidden}, {clientSecret: hidden}]
                  env: [{name: TOKEN, value: hidden}]
                  callback: https://demo.org/hidden
                  addresses: [https://demo.org/hidden]
                  tls.key: hidden
                """, GenericKubernetesResource.class);
        assertThat(CrdYaml.render(item)).contains("replicas", "one").doesNotContain("hidden", "annotations");
        assertThat(Serialization.asJson(item)).contains("hidden");
    }

    @Test
    @SuppressWarnings("unchecked")
    void instancePageUsesRealDefinitionAndReturnsOnlyMetadata() {
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        CustomResourceDefinition definition = definition();
        Resource<CustomResourceDefinition> live = mock(Resource.class);
        when(client.apiextensions().v1().customResourceDefinitions().withName(NAME)).thenReturn(live);
        when(live.get()).thenReturn(definition);
        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                op = mock(MixedOperation.class);
        when(client.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(op);
        when(op.inNamespace("demo")).thenReturn(op);
        GenericKubernetesResourceList items = new GenericKubernetesResourceList();
        items.setMetadata(new ListMetaBuilder().withContinue("next").withRemainingItemCount(2L).build());
        items.setItems(List.of(Serialization.unmarshal("""
                metadata: {name: w1, namespace: demo}
                spec: {password: hidden}
                """, GenericKubernetesResource.class)));
        when(op.list(50, "cursor")).thenReturn(items);
        CrdDTO.Page page =
                new CrdOperations(client).instances(new CrdDTO.Query("cluster", NAME, "demo", null, "cursor"));
        assertThat(page.continueToken()).isEqualTo("next");
        assertThat(page.remaining()).isEqualTo(2L);
        assertThat(page.items().getFirst().namespace()).isEqualTo("demo");
        assertThat(Serialization.asJson(page)).doesNotContain("hidden");
        verify(op).inNamespace("demo");
        verify(op, never()).list();
    }
}
