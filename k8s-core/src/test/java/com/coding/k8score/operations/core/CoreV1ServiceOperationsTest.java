package com.coding.k8score.operations.core;

import com.coding.k8score.converter.impl.core.CoreV1ServiceConverter;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import org.junit.jupiter.api.Test;


import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CoreV1ServiceOperationsTest {

    private final KubernetesClient client = mock(KubernetesClient.class);
    private final CoreV1ServiceOperations ops = new CoreV1ServiceOperations(client, new CoreV1ServiceConverter());

    @Test
    void api_version_is_core_v1() {
        assertThat(ops.apiVersion()).isEqualTo("v1");
    }

    /** 6379 → 16379：旧条目没人删，会和新条目同 nodePort（2026-10-31 的 duplicate nodePort）。 */
    @Test
    void removingExposureReplacesAllPortsAndKeepsAssignedAddressesAndMetadata() {
        var live = new ServiceBuilder().withNewMetadata().withName("svc").withResourceVersion("42")
                .addToAnnotations("owner", "team").endMetadata()
                .withNewSpec().withType("LoadBalancer").withClusterIP("10.1.1.1").withClusterIPs("10.1.1.1")
                .withExternalIPs("192.0.2.1").withHealthCheckNodePort(31400)
                .addNewPort().withPort(6379).withNodePort(31401).endPort().endSpec().build();
        var next = new ServiceBuilder().withNewMetadata().withName("svc").endMetadata()
                .withNewSpec().withType("ClusterIP").addNewPort().withPort(16379).endPort().endSpec().build();
        var updated = CoreV1ServiceOperations.prepareUpdate(live, next);
        assertThat(updated.getMetadata().getResourceVersion()).isEqualTo("42");
        assertThat(updated.getMetadata().getAnnotations()).containsEntry("owner", "team");
        var spec = updated.getSpec();
        assertThat(spec.getClusterIPs()).containsExactly("10.1.1.1");
        assertThat(spec.getPorts()).extracting(p -> p.getPort()).containsExactly(16379);
        assertThat(spec.getPorts().getFirst().getNodePort()).isNull();
        assertThat(spec.getExternalIPs()).isNullOrEmpty();
        assertThat(spec.getHealthCheckNodePort()).isNull();
    }
}
