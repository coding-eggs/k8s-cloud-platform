package com.coding.k8sserver.services;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NamespaceableResource;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证命名空间回收的状态与重试边界。 */
class NamespaceRecoveryWorkerTest {
    final Resource<Namespace> namespace = mock(Resource.class);
    final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    final NamespaceRecoveryWorker worker = new NamespaceRecoveryWorker(allocations, tenants, null, clients, null);

    PlatformTenantNamespace allocation(String state) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("a"); row.setTenantId("t"); row.setNamespace("demo"); row.setClusterId("c");
        row.setNamespaceUid("original"); row.setLifecycle(state); row.setExpiresAt(1L);
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaceOperations = client.namespaces();
        doReturn(namespace).when(namespaceOperations).withName("demo");
        when(clients.getAdminClient("c")).thenReturn(client);
        when(allocations.selectByClusterAndNs("c","demo")).thenReturn(List.of(row));
        PlatformTenant tenant = new PlatformTenant();
        tenant.setServiceAccount("tenant-a");
        when(tenants.selectByPrimaryKey("t")).thenReturn(tenant);
        return row;
    }
    Namespace live(String uid) {
        return new NamespaceBuilder().withNewMetadata().withUid(uid).withName("demo").withResourceVersion("18").endMetadata().build();
    }
    @Test void replacementIsNeverTouchedByAnOldTask() {
        for (String state : new String[]{"DELETING","STOPPING","RESTORING","ACTIVE"}) {
            PlatformTenantNamespace row = allocation(state);
            when(namespace.get()).thenReturn(live("replacement"));
            assertThatThrownBy(() -> worker.advance(row)).hasMessageContaining("UID");
        }
        verifyNoInteractions(allocations);
        verify(client, never()).pods();
        verify(client, never()).resourceQuotas();
    }
    @Test void expiredSpaceWaitsForAnAdministrator() {
        PlatformTenantNamespace row = allocation("ACTIVE");
        when(namespace.get()).thenReturn(live("original"));
        MixedOperation<RoleBinding, RoleBindingList, Resource<RoleBinding>> roles = client.rbac().roleBindings();
        NonNamespaceOperation bindings = mock(NonNamespaceOperation.class);
        doReturn(bindings).when(roles).inNamespace("demo");
        doReturn(mock(Resource.class)).when(bindings).withName(anyString());
        worker.advance(row);
        verify(allocations).transition("a","EXPIRED",null);
        verify(client, never()).pods();
        verify(client, never()).resourceQuotas();
    }
    @Test void expiredRenewalMustNotInitiatePodRecovery() {
        PlatformTenantNamespace row = allocation("RESTORING");
        when(namespace.get()).thenReturn(live("original"));
        worker.advance(row);
        verify(allocations).transition(eq("a"), eq("ACTIVE"), anyString());
        verify(client, never()).pods();
        verify(client, never()).resourceQuotas();
    }
    @Test void recoveryOnlyWakesSetsBlockedByItsOwnQuota() {
        ReplicaSet rs = new ReplicaSetBuilder()
                .withNewMetadata().withName("demo").endMetadata()
                .withNewSpec().withReplicas(1).endSpec()
                .withNewStatus().withReplicas(0)
                .addNewCondition().withType("ReplicaFailure").withStatus("True").withReason("FailedCreate")
                .withMessage("exceeded quota: platform-recovery, requested: count/pods=1").endCondition()
                .endStatus().build();
        assertThat(NamespaceRecoveryWorker.blockedByRecoveryQuota(rs)).isTrue();
        rs.getSpec().setReplicas(0);
        assertThat(NamespaceRecoveryWorker.blockedByRecoveryQuota(rs)).isFalse();
        rs.getSpec().setReplicas(1);
        rs.getStatus().setReplicas(1);
        assertThat(NamespaceRecoveryWorker.blockedByRecoveryQuota(rs)).isFalse();
        rs.getStatus().setReplicas(0);
        rs.getStatus().getConditions().getFirst().setMessage("exceeded quota: tenant, requested: count/pods=1");
        assertThat(NamespaceRecoveryWorker.blockedByRecoveryQuota(rs)).isFalse();
    }

    @Test void zeroingRequiresAnAdmissionDenialFromTheRecoveryQuota() {
        NamespaceableResource pod = mock(NamespaceableResource.class);
        doReturn(pod).when(client).resource(any(Pod.class));
        doReturn(pod).when(pod).dryRun();
        assertThatThrownBy(() -> worker.verifyPodAdmission(client, "demo")).hasMessageContaining("仍允许");
        when(pod.create()).thenThrow(new KubernetesClientException("unrelated rejection", 403, null));
        assertThatThrownBy(() -> worker.verifyPodAdmission(client, "demo")).hasMessageContaining("无法验证");
        doThrow(new KubernetesClientException(
                "exceeded quota: platform-recovery, requested: count/pods=1",403,null)).when(pod).create();
        worker.verifyPodAdmission(client, "demo");
        verify(client, never()).pods();
    }

    @Test void namespaceMustDisappearBeforeReleasingTheAllocation() {
        PlatformTenantNamespace row = allocation("DELETING");
        Namespace ns = live("original");
        ns.getMetadata().setDeletionTimestamp("2026-11-19T00:00:00Z");
        when(namespace.get()).thenReturn(ns,null);
        when(allocations.deleteByPrimaryKey("a")).thenReturn(1);
        worker.advance(row);
        verify(allocations, never()).deleteByPrimaryKey(anyString());
        worker.advance(row);
        verify(allocations).retireApplications(row);
        verify(allocations).retireMiddleware(row);
        verify(allocations).deleteByPrimaryKey("a");
    }

    @Test void conflictingCreationMarkerStopsDeletionEvenForTheSameUid() {
        PlatformTenantNamespace row = allocation("DELETING");
        Namespace ns = live("original");
        ns.getMetadata().getAnnotations().put("platform.coding/namespace-request","another");
        when(namespace.get()).thenReturn(ns);
        assertThatThrownBy(() -> worker.advance(row)).hasMessageContaining("原申请标识");
        verify(client, never()).rbac();
        verify(allocations, never()).deleteByPrimaryKey(anyString());
    }

    @Test void protectedSpaceIsBlockedEvenIfAlreadyQueued() {
        PlatformTenantNamespace row = allocation("DELETING");
        row.setNamespace("tekton-pipelines");
        assertThatThrownBy(() -> worker.advance(row)).hasMessageContaining("保护");
        verifyNoInteractions(allocations);
    }

    @Test void bindingMustHaveExactlyOneExpectedServiceAccountAndRole() {
        RoleBinding binding = new RoleBindingBuilder()
                .withNewMetadata().withName("tn-demo").endMetadata()
                .withNewRoleRef().withName("admin").withKind("ClusterRole").withApiGroup("rbac.authorization.k8s.io").endRoleRef()
                .addNewSubject().withKind("ServiceAccount").withName("tn-demo").withNamespace("platform-system").endSubject()
                .build();
        NamespaceRecoveryWorker.requireBinding(binding,"tn-demo","admin");
        binding.getSubjects().add(binding.getSubjects().getFirst());
        assertThatThrownBy(() -> NamespaceRecoveryWorker.requireBinding(binding,"tn-demo","admin")).hasMessageContaining("主体");
        binding.getSubjects().removeLast();
        binding.getRoleRef().setKind("Role");
        assertThatThrownBy(() -> NamespaceRecoveryWorker.requireBinding(binding,"tn-demo","admin")).hasMessageContaining("角色");
    }
}
