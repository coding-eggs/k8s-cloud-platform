package com.coding.k8score.factory;

import com.coding.common.models.k8s.ResourceType;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证不同客户端下命名空间资源的操作分派。 */
class KubernetesOperationsFactoryTest {

    private KubernetesOperationsFactory factory;

    @BeforeEach
    void setUp() {
        KubernetesClientFactory clientFactory = mock(KubernetesClientFactory.class);
        when(clientFactory.getAdminClient(anyString())).thenReturn(mock(KubernetesClient.class));
        when(clientFactory.getTenantClient(anyString(), anyString())).thenReturn(mock(KubernetesClient.class));
        factory = new KubernetesOperationsFactory(clientFactory, mock(K8sClusterMapper.class), null,
                Duration.ofHours(24));
    }

    @ParameterizedTest
    @CsvSource({
            "LIMIT_RANGE, v1", "RESOURCE_QUOTA, v1", "SERVICE, v1",
            "POD_MONITOR, monitoring.coreos.com/v1", "PROMETHEUS_RULE, monitoring.coreos.com/v1"
    })
    void resolvesNamespacedResourcesForBothClients(ResourceType type, String version) {
        assertThat(factory.getAdminNamespacedOperation(type, "c1").apiVersion()).isEqualTo(version);
        assertThat(factory.getNamespacedOperation(type, "c1", "t1").apiVersion()).isEqualTo(version);
    }

    @Test
    void resolvesNamespaceAtClusterScope() {
        assertThat(factory.getClusterOperation(ResourceType.NAMESPACE, "c1").apiVersion()).isEqualTo("v1");
    }
}
