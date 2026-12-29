package com.coding.k8sserver.services;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetList;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobList;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证命名空间回收的状态与重试边界。 */
class NamespaceRecoveryWorkerTest {
    private static final String MARKER = "platform.coding.com/recovery-allocation";
    final Resource<Namespace> namespace = mock();
    final Resource<RoleBinding> newBinding = mock();
    final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    final PlatformRbacTemplateMapper templates = mock();
    final NamespaceRecoveryWorker worker = new NamespaceRecoveryWorker(allocations, tenants, templates, clients, null);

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

    /** 显式提供命名空间内的操作对象，避免 Fabric8 的泛型返回值在深度模拟时丢失。 */
    private static <T, L, R extends Resource<T>> NonNamespaceOperation<T, L, R> inDemo(MixedOperation<T, L, R> operations) {
        NonNamespaceOperation<T, L, R> scoped = mock();
        when(operations.inNamespace("demo")).thenReturn(scoped);
        return scoped;
    }

    /** 模拟原空间和租户角色模板，允许各轮读取不同的绑定。 */
    private Resource<RoleBinding> prepareAccess(PlatformTenantNamespace row) {
        when(namespace.get()).thenReturn(live("original"));
        row.setRoleTemplateId("template");
        PlatformRbacTemplate template = new PlatformRbacTemplate();
        template.setName("admin");
        when(templates.selectByPrimaryKey("template")).thenReturn(template);
        Resource<RoleBinding> access = mock();
        NonNamespaceOperation<RoleBinding, RoleBindingList, Resource<RoleBinding>> bindings =
                inDemo(client.rbac().roleBindings());
        when(bindings.withName("tn-tenant-a")).thenReturn(access);
        when(bindings.resource(any(RoleBinding.class))).thenReturn(newBinding);
        return access;
    }

    private Resource<ResourceQuota> recoveryQuota() {
        Resource<ResourceQuota> quota = mock();
        when(inDemo(client.resourceQuotas()).withName("platform-recovery")).thenReturn(quota);
        return quota;
    }

    private void prepareWorkloads(CronJob... jobs) {
        CronJobList list = new CronJobList();
        list.setItems(List.of(jobs));
        when(inDemo(client.batch().v1().cronjobs()).list()).thenReturn(list);
        when(inDemo(client.apps().replicaSets()).list()).thenReturn(new ReplicaSetList());
    }

    private RoleBinding tenantBinding() {
        return new RoleBindingBuilder()
                .withNewMetadata().withName("tn-tenant-a").withResourceVersion("21").endMetadata()
                .withNewRoleRef().withName("tn-tpl-admin").withKind("ClusterRole").withApiGroup("rbac.authorization.k8s.io").endRoleRef()
                .addNewSubject().withKind("ServiceAccount").withName("tn-tenant-a").withNamespace("platform-system").endSubject()
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "STOPPING"})
    void revokingAccessEndsTheRoundBeforeExpiryOrStoppingPods(String state) {
        PlatformTenantNamespace row = allocation(state);
        Resource<RoleBinding> access = prepareAccess(row);
        RoleBinding binding = tenantBinding();
        when(access.get()).thenReturn(binding);
        // 若同轮继续停用，直接指出越过了撤权边界。
        doThrow(new AssertionError("撤权后应等待下一轮")).when(client).resourceQuotas();

        worker.advance(row);

        verify(client.resource(binding).lockResourceVersion("21")).delete();
        verify(allocations, never()).transition(anyString(), anyString(), any());
        verify(client, never()).resourceQuotas();
        verify(client, never()).pods();
    }

    @Test void restoreWaitsForQuotaRemovalThenResumesOnlyOwnedJobsAndRestoresAccess() {
        PlatformTenantNamespace row = allocation("RESTORING");
        row.setExpiresAt(null);
        Resource<RoleBinding> access = prepareAccess(row);
        ResourceQuota quota = new ResourceQuotaBuilder().withNewMetadata().withResourceVersion("22")
                .addToLabels(MARKER, "a").endMetadata().build();
        when(recoveryQuota().get()).thenReturn(quota).thenReturn(null);
        CronJob owned = new CronJobBuilder().withNewMetadata().addToAnnotations(MARKER, "a").endMetadata()
                .withNewSpec().withSuspend(true).endSpec().build();
        CronJob other = new CronJobBuilder(owned).editMetadata().addToAnnotations(MARKER, "other").endMetadata().build();
        prepareWorkloads(owned, other);

        // 排除准备模拟数据时的客户端调用，检查首轮没有提前恢复任务、授权或记录成功。
        clearInvocations(client);
        worker.advance(row);
        verify(client.resource(quota).lockResourceVersion("22")).delete();
        verify(client, never()).batch();
        verify(client.rbac().roleBindings().inNamespace("demo"), never()).resource(any(RoleBinding.class));
        verify(allocations, never()).transition(anyString(), anyString(), any());

        // 下一轮配额已消失，只有本次分配暂停的任务允许恢复。
        worker.advance(row);

        verify(client.resource(owned).lockResourceVersion()).update();
        assertThat(owned.getSpec().getSuspend()).isFalse();
        assertThat(owned.getMetadata().getAnnotations()).doesNotContainKey(MARKER);
        assertThat(other.getSpec().getSuspend()).isTrue();
        verify(client, never()).resource(other);
        verify(access, times(3)).get();
        // 恢复的绑定仍使用原模板和系统命名空间中的租户服务账号。
        ArgumentCaptor<RoleBinding> binding = ArgumentCaptor.forClass(RoleBinding.class);
        verify(client.rbac().roleBindings().inNamespace("demo")).resource(binding.capture());
        RoleBinding expected = tenantBinding();
        RoleBinding restored = binding.getValue();
        assertThat(restored.getMetadata().getNamespace()).isEqualTo("demo");
        assertThat(restored.getMetadata().getName()).isEqualTo("tn-tenant-a");
        assertThat(restored.getRoleRef()).isEqualTo(expected.getRoleRef());
        assertThat(restored.getSubjects()).isEqualTo(expected.getSubjects());
        InOrder order = inOrder(newBinding, allocations);
        order.verify(newBinding).create();
        order.verify(allocations).transition("a", "ACTIVE", null);
    }

    @Test void restoreLeavesAnotherAllocationsQuotaUntouched() {
        PlatformTenantNamespace row = allocation("RESTORING");
        row.setExpiresAt(null);
        prepareAccess(row);
        ResourceQuota other = new ResourceQuotaBuilder().withNewMetadata().addToLabels(MARKER, "other")
                .endMetadata().build();
        when(recoveryQuota().get()).thenReturn(other);

        assertThatThrownBy(() -> worker.advance(row)).hasMessageContaining("回收配额归属不符");
        verify(client, never()).resource(other);
        verify(client, never()).batch();
        verify(allocations, never()).transition(anyString(), anyString(), any());
    }

    @Test void conflictingBindingAppearingDuringRestorePreventsActivation() {
        PlatformTenantNamespace row = allocation("RESTORING");
        row.setExpiresAt(Long.MAX_VALUE);
        Resource<RoleBinding> access = prepareAccess(row);
        RoleBinding replacement = tenantBinding();
        replacement.getRoleRef().setName("unrelated");
        when(access.get()).thenReturn(null, replacement);
        recoveryQuota();
        prepareWorkloads();

        assertThatThrownBy(() -> worker.advance(row)).hasMessageContaining("同名 RoleBinding");
        verify(client.rbac().roleBindings().inNamespace("demo"), never()).resource(any(RoleBinding.class));
        verify(allocations, never()).transition(anyString(), anyString(), any());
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
        prepareAccess(row);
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
        NamespaceableResource<Pod> pod = mock();
        doReturn(pod).when(client).resource(any(Pod.class));
        doReturn(pod).when(pod).dryRun();
        assertThatThrownBy(() -> worker.verifyPodAdmission(client, "demo")).hasMessageContaining("仍允许");
        when(pod.create()).thenThrow(new KubernetesClientException("r12-private-rejection", 403, null));
        assertThatThrownBy(() -> worker.verifyPodAdmission(client, "demo"))
                .hasMessageContaining("无法验证").hasMessageNotContaining("r12-private");
        doThrow(new KubernetesClientException(
                "exceeded quota: platform-recovery, requested: count/pods=1",403,null)).when(pod).create();
        worker.verifyPodAdmission(client, "demo");
        verify(client, never()).pods();
    }

    @Test void namespaceMustDisappearBeforeReleasingTheAllocation() {
        PlatformTenantNamespace row = allocation("DELETING");
        prepareAccess(row);
        Namespace ns = live("original");
        Namespace deleting = live("original");
        deleting.getMetadata().setDeletionTimestamp("2026-11-19T00:00:00Z");
        when(namespace.get()).thenReturn(ns, deleting, null);
        when(allocations.deleteByPrimaryKey("a")).thenReturn(1);
        // 发出删除请求和等待 finalizer 时都不能提前清账。
        worker.advance(row);
        verify(client.resource(ns).lockResourceVersion("18")).delete();
        verify(allocations, never()).deleteByPrimaryKey(anyString());
        worker.advance(row);
        verify(allocations).transition(eq("a"), eq("DELETING"), contains("finalizer"));
        verify(allocations, never()).releasePorts(row);
        verify(allocations, never()).deleteByPrimaryKey(anyString());

        // 集群确认空间消失后，依次清理关联数据，最后删除分配记录。
        worker.advance(row);
        InOrder order = inOrder(allocations);
        order.verify(allocations, times(2)).requireDeletable(row);
        order.verify(allocations).releasePorts(row);
        order.verify(allocations).removeReferences(row);
        order.verify(allocations).removeExposures(row);
        order.verify(allocations).retirePipelineRuns(row);
        order.verify(allocations).removePipelines(row);
        order.verify(allocations).removePlans(row);
        order.verify(allocations).closeRequests(row);
        order.verify(allocations).retireApplications(row);
        order.verify(allocations).retireMiddleware(row);
        order.verify(allocations).deleteByPrimaryKey("a");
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

    /** 原事务先回滚，再锁定并核对状态，独立事务只写安全原因。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void recoveryFailureIsRedactedWithoutChangingTheTransactionBoundary(CapturedOutput output) {
        PlatformTenantNamespace row = allocation("DELETING");
        when(allocations.lock("a")).thenReturn(row);
        when(namespace.get()).thenThrow(new KubernetesClientException("r12-private-body", 503, null));
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        SimpleTransactionStatus first = new SimpleTransactionStatus();
        SimpleTransactionStatus second = new SimpleTransactionStatus();
        when(transactions.getTransaction(any())).thenReturn(first, second);
        NamespaceRecoveryWorker recovering = new NamespaceRecoveryWorker(allocations, tenants, templates, clients,
                new TransactionTemplate(transactions));

        assertThatThrownBy(() -> recovering.retry("a", "DELETING"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("重试未完成");
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        InOrder order = inOrder(transactions, allocations);
        order.verify(allocations).lock("a");
        order.verify(allocations).attempted("a");
        order.verify(transactions).rollback(first);
        order.verify(allocations).lock("a");
        order.verify(allocations).transition(eq("a"), eq("DELETING"), message.capture());
        order.verify(transactions).commit(second);
        assertThat(message.getValue()).isNotBlank().doesNotContain("r12-private");
        assertThat(output.getAll()).doesNotContain("r12-private");
    }

    /** 平台自身的回收保护提示仍可读，过期任务不能覆盖新状态。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recoveryReasonRequiresTheOriginalState(boolean changed) {
        PlatformTenantNamespace row = allocation("STOPPING");
        row.setNamespaceUid(null);
        PlatformTenantNamespace latest = changed ? allocation("ACTIVE") : row;
        when(allocations.lock("a")).thenReturn(row, latest);
        when(allocations.due()).thenReturn(List.of("a"));
        NamespaceRecoveryWorker recovering = new NamespaceRecoveryWorker(allocations, tenants, templates, clients,
                new TransactionTemplate(mock(PlatformTransactionManager.class)));

        recovering.reconcile();

        if (changed) {
            verify(allocations, never()).transition(anyString(), anyString(), any());
        } else {
            verify(allocations).transition("a", "STOPPING", "缺少原空间 UID");
        }
    }
}
