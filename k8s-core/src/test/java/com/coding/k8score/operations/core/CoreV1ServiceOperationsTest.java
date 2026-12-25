package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证服务暴露方式切换与端口更新。 */
class CoreV1ServiceOperationsTest {

    /** 6379 → 16379：旧条目没人删，会和新条目同 nodePort（2026-10-31 的 duplicate nodePort）。 */
    @Test
    void removingExposureReplacesAllPortsAndKeepsAssignedAddressesAndMetadata() {
        Service live = new ServiceBuilder().withNewMetadata().withName("svc").withResourceVersion("42")
                .addToAnnotations("owner", "team").endMetadata()
                .withNewSpec().withType("LoadBalancer").withClusterIP("10.1.1.1").withClusterIPs("10.1.1.1")
                .withExternalIPs("192.0.2.1").withHealthCheckNodePort(31400)
                .addNewPort().withPort(6379).withNodePort(31401).endPort().endSpec().build();
        Service next = new ServiceBuilder().withNewMetadata().withName("svc").endMetadata()
                .withNewSpec().withType("ClusterIP").addNewPort().withPort(16379).endPort().endSpec().build();
        Service updated = CoreV1ServiceOperations.prepareUpdate(live, next);
        assertThat(updated.getMetadata().getResourceVersion()).isEqualTo("42");
        assertThat(updated.getMetadata().getAnnotations()).containsEntry("owner", "team");
        ServiceSpec spec = updated.getSpec();
        assertThat(spec.getClusterIPs()).containsExactly("10.1.1.1");
        assertThat(spec.getPorts()).extracting(p -> p.getPort()).containsExactly(16379);
        assertThat(spec.getPorts().getFirst().getNodePort()).isNull();
        assertThat(spec.getExternalIPs()).isNullOrEmpty();
        assertThat(spec.getHealthCheckNodePort()).isNull();
    }
}
