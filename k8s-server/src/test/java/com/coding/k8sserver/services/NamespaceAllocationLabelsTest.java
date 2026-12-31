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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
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

    /** 每条分配单独进入事务，一条加锁失败不会阻断下一条，已停止的分配不再同步。 */
    @Test
    void backfillKeepsTransactionsIndependentAndRechecksState() throws InterruptedException {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        CountDownLatch finished = new CountDownLatch(2);
        PlatformTenantNamespace failed = new PlatformTenantNamespace();
        failed.setId("failed");
        when(allocations.listAllActive()).thenReturn(List.of(failed, row));
        when(allocations.lock("failed")).thenThrow(new IllegalStateException("lock"));
        row.setLifecycle("STOPPED");
        when(allocations.lock("current")).thenReturn(row);
        doAnswer(call -> {
            Consumer<TransactionStatus> work = call.getArgument(0);
            try {
                work.accept(mock(TransactionStatus.class));
            } finally {
                finished.countDown();
            }
            return null;
        }).when(tx).executeWithoutResult(any());

        new NamespaceAllocationLabels(allocations, clients, tx).backfill();

        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        verify(tx, times(2)).executeWithoutResult(any());
        verify(allocations).lock("current");
        verify(allocations, never()).selectByPrimaryKey(anyString());
    }
}
