package com.coding.k8sserver.services;

import com.coding.common.security.NamespaceOwnership;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证命名空间归属标签与分配记录的对应。 */
class NamespaceAllocationLabelsTest {
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final KubernetesClientFactory clients = mock();
    private final NamespaceAllocationLabels service = new NamespaceAllocationLabels(allocations, clients, null);
    private final PlatformTenantNamespace row = new PlatformTenantNamespace();
    private final Namespace ns = new NamespaceBuilder().withNewMetadata().withName("demo").withUid("uid")
            .withResourceVersion("42").addToLabels("other", "keep").endMetadata().build();

    NamespaceAllocationLabelsTest() {
        row.setId("current");
        row.setLifecycle("ACTIVE");
        row.setClusterId("c");
        row.setNamespace("demo");
        row.setNamespaceUid("uid");
        when(allocations.selectByPrimaryKey("current")).thenReturn(row);
        when(allocations.selectByClusterAndNs("c", "demo")).thenReturn(List.of(row));
        when(clients.getAdminClient("c")).thenReturn(client);
        Resource<Namespace> named = mock();
        when(client.namespaces().withName("demo")).thenReturn(named);
        when(named.get()).thenReturn(ns);
    }

    @Test void appliesOnceWithOptimisticLockAndRetainsOtherLabels() {
        service.ensure("current");
        service.ensure("current");
        assertThat(ns.getMetadata().getLabels()).containsEntry(NamespaceOwnership.LABEL, "current")
                .containsEntry("other", "keep");
        verify(client.resource(ns).lockResourceVersion("42")).update();
    }

    @Test void refusesRecreatedSpaceConflictingIdAndStoppedAllocation() {
        row.setNamespaceUid("old");
        assertThatThrownBy(() -> service.ensure("current")).isInstanceOf(RuntimeException.class);
        row.setNamespaceUid("uid");
        ns.getMetadata().getLabels().put(NamespaceOwnership.LABEL, "other");
        assertThatThrownBy(() -> service.ensure("current")).isInstanceOf(RuntimeException.class);
        ns.getMetadata().getLabels().remove(NamespaceOwnership.LABEL);
        row.setLifecycle("STOPPED");
        assertThatThrownBy(() -> service.ensure("current")).isInstanceOf(RuntimeException.class);
        verify(client, never()).resource(any(Namespace.class));
    }
}
