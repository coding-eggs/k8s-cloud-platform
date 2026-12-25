package com.coding.k8sserver.services;

import com.coding.data.mapper.auth.*;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.snapshot.SnapshotAutomationOperations;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.time.Instant;
import java.util.List;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证快照任务的自动调度和状态推进。 */
class SnapshotAutomationWorkerTest {
    final SnapshotAutomationMapper rows=mock();
    final PlatformTenantNamespaceMapper allocations=mock();
    final PlatformTenantMapper tenants=mock();
    final KubernetesClientFactory clients=mock();
    final SnapshotAutomationWorker worker=new SnapshotAutomationWorker(rows,allocations,tenants,clients,null,
            mock(PlatformUserMapper.class),mock(PlatformUserRoleMapper.class),mock(PlatformUserTenantRoleMapper.class),
            mock(PlatformPermissionMapper.class),"image");

    @Test void repeatAndPauseNeverEnqueueTheSameTick() {
        SnapshotPlan plan=new SnapshotPlan();
        plan.setId("plan"); plan.setZoneId("Asia/Shanghai"); plan.setLocalTime("09:00");
        when(rows.lockPlan("plan")).thenReturn(plan);
        long now=Instant.parse("2026-12-10T04:12:00Z").toEpochMilli();
        plan.setPaused(true);
        worker.enqueue("plan",now);
        verify(rows,never()).insertRun(any());
        plan.setPaused(false);
        worker.enqueue("plan",now);
        worker.enqueue("plan",now);
        ArgumentCaptor<SnapshotRun> run=ArgumentCaptor.forClass(SnapshotRun.class);
        verify(rows).insertRun(run.capture());
        assertThat(run.getValue().getDueAt()).isEqualTo(Instant.parse("2026-12-10T01:00:00Z").toEpochMilli());
        assertThat(run.getValue().getSnapshotName()).isEqualTo("ss-plan-"+run.getValue().getDueAt());
        assertThat(plan.getNextAt()).isGreaterThan(now);
    }

    @Test void revokedVerifierFailsBeforeUsingAnyClusterCredentials() {
        SnapshotRun run=new SnapshotRun();
        run.setId("run"); run.setPlanId("plan"); run.setKind("VERIFY"); run.setState("PENDING");
        run.setAllocationId("allocation"); run.setOwnerName("old");
        SnapshotPlan plan=new SnapshotPlan(); plan.setChannel("pager");
        when(rows.lockPlan("plan")).thenReturn(plan);
        when(rows.lockRun("run")).thenReturn(run);
        PlatformTenantNamespace allocation=new PlatformTenantNamespace();
        allocation.setTenantId("t"); allocation.setLifecycle("ACTIVE");
        when(allocations.lock("allocation")).thenReturn(allocation);
        PlatformTenant tenant=new PlatformTenant(); tenant.setStatus((byte)1);
        when(tenants.selectByPrimaryKey("t")).thenReturn(tenant);
        worker.advance("run",100L);
        assertThat(run.getState()).isEqualTo("FAILED");
        assertThat(run.getMessage()).contains("权限");
        assertThat(run.getNoticeState()).isEqualTo("PENDING");
        verifyNoInteractions(clients);
    }

    @Test void scheduledBackupContinuesForOriginalActiveAllocationAfterOwnerLeaves() {
        SnapshotRun run=new SnapshotRun();
        run.setId("r"); run.setPlanId("p"); run.setKind("SNAPSHOT"); run.setState("PENDING");
        run.setAllocationId("a"); run.setOwnerName("departed");
        SnapshotPlan plan=new SnapshotPlan(); plan.setAllocationId("a");
        when(rows.lockRun("r")).thenReturn(run);
        when(rows.lockPlan("p")).thenReturn(plan);
        PlatformTenantNamespace allocation=new PlatformTenantNamespace();
        allocation.setTenantId("t"); allocation.setLifecycle("ACTIVE");
        allocation.setClusterId("c"); allocation.setNamespace("ns"); allocation.setNamespaceUid("uid");
        when(allocations.lock("a")).thenReturn(allocation);
        PlatformTenant tenant=new PlatformTenant(); tenant.setStatus((byte)1);
        when(tenants.selectByPrimaryKey("t")).thenReturn(tenant);
        KubernetesClient admin=mock(RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("c")).thenReturn(admin);
        Resource<Namespace> ns=mock();
        when(admin.namespaces().withName("ns")).thenReturn(ns);
        when(ns.get()).thenReturn(new NamespaceBuilder()
                .withNewMetadata().withUid("uid").endMetadata().build());
        worker.advance("r",100L);
        assertThat(run.getNamespaceUid()).isEqualTo("uid");
        assertThat(run.getState()).isEqualTo("PENDING");
    }

    @Test void rotationDefersVerificationAndRetriesAnAcceptedDelete() {
        SnapshotPlan plan=new SnapshotPlan(); plan.setId("p"); plan.setRetainCount(1);
        SnapshotRun keep=new SnapshotRun(); SnapshotRun old=new SnapshotRun(); old.setId("old");
        when(rows.retained("p")).thenReturn(List.of(keep,old));
        when(rows.verifying(old)).thenReturn(1,0,0);
        SnapshotAutomationOperations ops=mock(SnapshotAutomationOperations.class);
        when(ops.isRetainedReady(keep)).thenReturn(true);
        when(ops.prune(old)).thenReturn(false,true);
        assertThat(worker.rotate(plan,ops)).isFalse();
        verify(ops,never()).prune(old);
        assertThat(worker.rotate(plan,ops)).isFalse();
        assertThat(worker.rotate(plan,ops)).isTrue();
        verify(rows).retire("old");
        verify(ops,never()).prune(keep);
    }

    @Test void cleanupAfterAnExpiredAllocationChecksOriginalNamespaceWithoutCreatorCredentials() {
        SnapshotRun r=new SnapshotRun(); r.setId("r"); r.setAllocationId("a"); r.setKind("VERIFY");
        r.setState("FAILED"); r.setNamespaceUid("original"); r.setCleanupPending(true);
        r.setMessage("验证卷挂载失败");
        when(rows.lockRun("r")).thenReturn(r);
        PlatformTenantNamespace allocation=new PlatformTenantNamespace();
        allocation.setNamespace("demo"); allocation.setClusterId("c"); allocation.setLifecycle("EXPIRED");
        when(allocations.lock("a")).thenReturn(allocation);
        KubernetesClient admin=mock(KubernetesClient.class,RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("c")).thenReturn(admin);
        Resource<Namespace> named=mock();
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces=admin.namespaces();
        doReturn(named).when(namespaces).withName("demo");
        when(named.get()).thenReturn(new NamespaceBuilder().withNewMetadata().withUid("replacement").endMetadata().build());
        worker.advance("r",100L);
        assertThat(r.isCleanupPending()).isFalse();
        assertThat(r.getMessage()).isEqualTo("验证卷挂载失败");
        verifyNoInteractions(tenants);
        verify(admin,never()).pods();
        verify(clients,never()).getTenantClient(any(),any());
    }
}
