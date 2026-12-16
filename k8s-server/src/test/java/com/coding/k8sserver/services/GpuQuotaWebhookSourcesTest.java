package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceBuilder;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceList;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuQuotaWebhookSourcesTest {
    private final KubernetesClientFactory clients = mock();
    private final GpuQuotaWebhookProperties settings = new GpuQuotaWebhookProperties();
    private final GpuQuotaWebhookSources sources = new GpuQuotaWebhookSources(settings, clients);

    @Test void rejectsRequestsUntilAnEndpointAndDedicatedSourceAreConfigured() {
        assertThat(sources.allows("west", "192.0.2.1")).isFalse();
        settings.setSourceIps(Map.of("west", "192.0.2.1"));
        assertThat(sources.allows("west", "192.0.2.1")).isFalse();
        settings.setBaseUrl("http://admission.example.org");
        assertThat(sources.allows("west", "192.0.2.1")).isFalse();
        settings.setBaseUrl("https://admission.example.org");
        assertThat(sources.allows("west", "192.0.2.1")).isTrue();
        assertThat(sources.allows("unknown", "192.0.2.1")).isFalse();
        settings.setServiceClusterId("west");
        assertThat(sources.allows("west", "192.0.2.1")).isFalse();
        verifyNoInteractions(clients);
    }

    private void localCluster() {
        settings.setServiceNamespace("ingress");
        settings.setServiceClusterId("local");
        var client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("local")).thenReturn(client);
        var slice = new EndpointSliceBuilder().withAddressType("IPv4")
                .addNewEndpoint().addToAddresses("192.0.2.1").withNewConditions().withReady(true).endConditions().endEndpoint()
                .addNewEndpoint().addToAddresses("192.0.2.2").withNewConditions().withReady(false).endConditions().endEndpoint()
                .addNewEndpoint().addToAddresses("192.0.2.3").withNewConditions().withReady(true)
                .withTerminating(true).endConditions().endEndpoint().build();
        NonNamespaceOperation<EndpointSlice, EndpointSliceList, Resource<EndpointSlice>> ns = mock();
        when(client.discovery().v1().endpointSlices().inNamespace("default")).thenReturn(ns);
        when(ns.withLabel("kubernetes.io/service-name", "kubernetes")).thenReturn(ns);
        when(ns.list()).thenReturn(new EndpointSliceListBuilder().addToItems(slice).build());
    }

    @Test void discoversOnlyReadyLocalControlPlanePeersAndCachesLookups() {
        localCluster();
        assertThat(sources.allows("local", "192.0.2.1")).isTrue();
        assertThat(sources.allows("local", "192.0.2.2")).isFalse();
        assertThat(sources.allows("local", "192.0.2.3")).isFalse();
        verify(clients, times(1)).getAdminClient("local");
    }

    @Test void rejectsUnknownOrSharedPeersIncludingBothSidesOfLocalRemoteCollisions() {
        settings.setServiceClusterId("local");
        assertThatThrownBy(() -> sources.addresses("unknown")).hasMessageContaining("source-ips");
        verifyNoInteractions(clients);
        localCluster();
        settings.setSourceIps(Map.of("east", "192.0.2.1"));
        assertThatThrownBy(() -> sources.addresses("east")).hasMessageContaining("共用");
        assertThatThrownBy(() -> sources.addresses("local")).hasMessageContaining("共用");
        settings.setSourceIps(Map.of("east", "2001:db8::1", "west", "2001:db8:0:0::1", "local", "192.0.2.1"));
        assertThatThrownBy(() -> sources.addresses("east")).hasMessageContaining("共用");
    }

    @Test void explicitOverridesRequireLiteralAddressesAndNeverReadTheCluster() {
        settings.setServiceClusterId("local");
        settings.setServiceNamespace("ingress");
        settings.setSourceIps(Map.of("local", "192.0.2.10, 2001:db8::2"));
        assertThat(sources.allows("local", "2001:db8:0:0::2")).isTrue();
        assertThat(sources.allows("local", "192.0.2.1")).isFalse();
        settings.setSourceIps(Map.of("local", "proxy.example.org"));
        assertThatThrownBy(() -> sources.addresses("local")).hasMessageContaining("IP");
        verifyNoInteractions(clients);
    }
}
