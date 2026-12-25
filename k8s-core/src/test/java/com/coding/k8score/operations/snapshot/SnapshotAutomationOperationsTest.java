package com.coding.k8score.operations.snapshot;

import com.coding.data.models.k8s.SnapshotRun;
import com.coding.data.models.k8s.SnapshotPlan;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.api.model.storage.StorageClassBuilder;
import io.fabric8.kubernetes.api.model.storage.StorageClassList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.NamespaceableResource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证手工创建和同名重建资源的归属保护。 */
class SnapshotAutomationOperationsTest {
    final KubernetesClient tenant=mock(KubernetesClient.class,RETURNS_DEEP_STUBS);
    final KubernetesClient admin=mock(KubernetesClient.class,RETURNS_DEEP_STUBS);
    final SnapshotAutomationOperations ops=new SnapshotAutomationOperations(tenant,admin,"demo");

    SnapshotRun run() {
        SnapshotRun r=new SnapshotRun();
        r.setId("123"); r.setOwnerToken("private-token"); r.setSnapshotName("backup"); r.setSnapshotUid("source");
        r.setAccessMode("ReadWriteOnce"); r.setSize("1Gi"); r.setStorageClassName("delayed");
        return r;
    }

    NonNamespaceOperation<Pod,PodList,PodResource> pods() {
        MixedOperation<Pod, PodList, PodResource> operations=tenant.pods();
        NonNamespaceOperation<Pod,PodList,PodResource> scoped=mock();
        doReturn(scoped).when(operations).inNamespace("demo");
        return scoped;
    }

    NonNamespaceOperation<PersistentVolumeClaim,PersistentVolumeClaimList,Resource<PersistentVolumeClaim>> claims() {
        MixedOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> operations=tenant.persistentVolumeClaims();
        NonNamespaceOperation<PersistentVolumeClaim,PersistentVolumeClaimList,Resource<PersistentVolumeClaim>> scoped=mock();
        doReturn(scoped).when(operations).inNamespace("demo");
        return scoped;
    }

    @Test void manualAndRecreatedResourcesAreProtected() {
        Pod live=new PodBuilder().withNewMetadata().withUid("new").endMetadata().build();
        SnapshotRun r=run();
        assertThat(SnapshotAutomationOperations.owned(live,r,null)).isFalse();
        live.getMetadata().setLabels(Map.of("platform.coding.com/snapshot-run",r.getId(),"platform.coding.com/snapshot-proof",
                SnapshotAutomationOperations.signature(r,"old")));
        assertThat(SnapshotAutomationOperations.owned(live,r,"old")).isFalse();
        assertThat(SnapshotAutomationOperations.owned(live,r,null)).isFalse();
        assertThat(SnapshotAutomationOperations.owned(live,r,"new")).isTrue();
        live.getMetadata().setUid("old");
        assertThat(SnapshotAutomationOperations.owned(live,r,null)).isTrue();
    }

    @SuppressWarnings("unchecked")
    void source(String mode) {
        GenericKubernetesResource snap=new GenericKubernetesResource();
        snap.setMetadata(new ObjectMetaBuilder().withName("backup").withNamespace("demo").withUid("source").build());
        snap.setAdditionalProperty("status",Map.of("readyToUse",true,"boundVolumeSnapshotContentName","content"));
        Resource<GenericKubernetesResource> named=mock();
        MixedOperation<GenericKubernetesResource,GenericKubernetesResourceList,Resource<GenericKubernetesResource>> snapshots =
                mock(MixedOperation.class,RETURNS_DEEP_STUBS);
        when(tenant.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(snapshots);
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> inNamespace=snapshots.inNamespace("demo");
        doReturn(named).when(inNamespace).withName("backup");
        when(named.get()).thenReturn(snap);
        GenericKubernetesResource content=new GenericKubernetesResource();
        content.setAdditionalProperty("spec",Map.of("sourceVolumeMode",mode,"volumeSnapshotRef",
                Map.of("name","backup","namespace","demo","uid","source")));
        Resource<GenericKubernetesResource> linked=mock();
        MixedOperation<GenericKubernetesResource,GenericKubernetesResourceList,Resource<GenericKubernetesResource>> contents=mock();
        when(admin.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(contents);
        doReturn(linked).when(contents).withName("content");
        when(linked.get()).thenReturn(content);
    }

    @Test void blockVolumesRecordUnsupportedWithoutCreatingFilesystemResources() {
        source("Block");
        assertThatThrownBy(() -> ops.verify(run(),"image")).hasMessageContaining("块卷");
        verify(tenant,never()).persistentVolumeClaims();
    }

    @Test void pendingPvcStartsAReadOnlyConsumerAndOnlyRealContainerSuccessPasses() {
        source("Filesystem");
        SnapshotRun r=run();
        r.setPvcUid("pvc");
        r.setPodCursor("43");
        Resource<PersistentVolumeClaim> claim=mock();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> claims=claims();
        doReturn(claim).when(claims).withName("sv-123");
        PersistentVolumeClaim pending=new PersistentVolumeClaimBuilder().withNewMetadata().withName("sv-123").withUid("pvc")
                .addToLabels("platform.coding.com/snapshot-run","123").endMetadata()
                .withNewSpec().withNewDataSource().withName("backup").endDataSource().endSpec()
                .withNewStatus().withPhase("Pending").endStatus().build();
        when(claim.get()).thenReturn(pending);
        PodResource reader=mock();
        NonNamespaceOperation<Pod, PodList, PodResource> pods=pods();
        doReturn(reader).when(pods).withName("sv-123");
        Pod created=ops.readerPod(r,"image"); created.getMetadata().setUid("pod");
        PodResource podCreation=mock(PodResource.class);
        doReturn(podCreation).when(pods).resource(any(Pod.class));
        when(podCreation.create()).thenReturn(created);
        NamespaceableResource<Pod> patch=mock();
        doReturn(patch).when(tenant).resource(created);
        assertThat(ops.verify(r,"image")).isFalse();
        assertThat(r.getPodUid()).isEqualTo("pod");
        assertThat(created.getSpec().getVolumes().getFirst().getPersistentVolumeClaim().getReadOnly()).isTrue();
        assertThat(created.getSpec().getContainers().getFirst().getVolumeMounts().getFirst().getReadOnly()).isTrue();
        assertThat(created.getSpec().getContainers().getFirst().getCommand()).contains("ls -A /restore >/dev/null");
        when(reader.get()).thenReturn(created);
        created.setStatus(new PodStatusBuilder().withPhase("Succeeded").build());
        assertThat(ops.verify(r,"image")).isFalse();
        created.setStatus(new PodStatusBuilder().withPhase("Failed").addNewContainerStatus().withName("reader")
                .withNewState().withNewTerminated().withExitCode(1).endTerminated().endState().endContainerStatus().build());
        assertThatThrownBy(() -> ops.verify(r,"image")).hasMessageContaining("退出码 1");
        created.getStatus().setPhase("Succeeded");
        created.getStatus().getContainerStatuses().getFirst().getState().getTerminated().setExitCode(0);
        assertThat(ops.verify(r,"image")).isTrue();
    }

    @Test void cleanupWaitsForPodDeletionAndLeavesReplacementPvcAlone() {
        SnapshotRun r=run(); r.setPodUid("pod"); r.setPvcUid("pvc");
        Pod deleting=ops.readerPod(r,"image");
        deleting.getMetadata().setUid("pod"); deleting.getMetadata().setDeletionTimestamp("2026-12-09T00:00:00Z");
        PodResource pod=mock();
        NonNamespaceOperation<Pod, PodList, PodResource> pods=pods();
        doReturn(pod).when(pods).withName("sv-123");
        when(pod.get()).thenReturn(deleting,null);
        assertThat(ops.cleanup(r)).isFalse();
        verify(tenant,never()).persistentVolumeClaims();
        Resource<PersistentVolumeClaim> claim=mock();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> claims=claims();
        doReturn(claim).when(claims).withName("sv-123");
        when(claim.get()).thenReturn(new PersistentVolumeClaimBuilder().withNewMetadata().withUid("replacement")
                .addToLabels("platform.coding.com/snapshot-run","123").endMetadata().build());
        assertThat(ops.cleanup(r)).isTrue();
        verify(tenant,never()).resource(any(PersistentVolumeClaim.class));
    }

    @Test void missingCreateReceiptAndSignatureRequiresOperatorReview() {
        SnapshotRun r=run();
        Pod unsealed=ops.readerPod(r,"image");
        unsealed.getMetadata().setUid("unknown-uid");
        PodResource named=mock();
        NonNamespaceOperation<Pod, PodList, PodResource> scoped=pods();
        doReturn(named).when(scoped).withName("sv-123");
        when(named.get()).thenReturn(unsealed);
        assertThatThrownBy(() -> ops.cleanup(r)).isInstanceOf(SnapshotAutomationOperations.UnprovenIdentity.class)
                .hasMessageContaining("demo/sv-123").hasMessageContaining("unknown-uid");
        verify(tenant,never()).resource(any(Pod.class));
    }

    @Test void priorEnqueuedTickNeverCreatesAfterPauseThenResume() {
        SnapshotRun r=run(); r.setDueAt(9); r.setSnapshotUid(null);
        SnapshotPlan plan=new SnapshotPlan(); plan.setPaused(false); plan.setSkipBefore(10);
        MixedOperation<GenericKubernetesResource,GenericKubernetesResourceList,Resource<GenericKubernetesResource>> snaps=
                mock(MixedOperation.class,RETURNS_DEEP_STUBS);
        when(tenant.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(snaps);
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> scope=snaps.inNamespace("demo");
        Resource<GenericKubernetesResource> named=mock();
        doReturn(named).when(scope).withName("backup");
        assertThat(ops.snapshot(r,plan)).isEqualTo(SnapshotAutomationOperations.SnapshotProgress.SKIPPED);
        verify(tenant,never()).persistentVolumeClaims();
    }

    /** 模拟快照已创建但响应丢失，检查重试能否识别已创建的对象。 */
    @Test void lostSnapshotCreateResponseResumesAndNeverCreatesTwice() {
        SnapshotRun r=run(); r.setSnapshotUid(null);
        SnapshotPlan plan=new SnapshotPlan(); plan.setPvcName("data"); plan.setPvcUid("pvc"); plan.setClassName("fast");
        Resource<PersistentVolumeClaim> claim=mock();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> claims=claims();
        doReturn(claim).when(claims).withName("data");
        when(claim.get()).thenReturn(new PersistentVolumeClaimBuilder().withNewMetadata().withUid("pvc").endMetadata()
                .withNewSpec().withStorageClassName("external").endSpec()
                .withNewStatus().withPhase("Bound").endStatus().build());
        NonNamespaceOperation<StorageClass, StorageClassList, Resource<StorageClass>> storageClasses =
                admin.storage().v1().storageClasses();
        Resource<StorageClass> storageClass = mock();
        doReturn(storageClass).when(storageClasses).withName("external");
        when(storageClass.get()).thenReturn(new StorageClassBuilder().withProvisioner("external.csi").build());
        MixedOperation<GenericKubernetesResource,GenericKubernetesResourceList,Resource<GenericKubernetesResource>> snapshotClasses = mock();
        when(admin.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(snapshotClasses);
        Resource<GenericKubernetesResource> snapshotClass = mock();
        doReturn(snapshotClass).when(snapshotClasses).withName("fast");
        GenericKubernetesResource ready = new GenericKubernetesResource();
        ready.setAdditionalProperty("driver", "external.csi");
        when(snapshotClass.get()).thenReturn(ready);
        MixedOperation<GenericKubernetesResource,GenericKubernetesResourceList,Resource<GenericKubernetesResource>> snaps=
                mock(MixedOperation.class,RETURNS_DEEP_STUBS);
        when(tenant.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(snaps);
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> scoped=snaps.inNamespace("demo");
        Resource<GenericKubernetesResource> named=mock(), creation=mock();
        doReturn(named).when(scoped).withName("backup");
        doReturn(creation).when(scoped).resource(any(GenericKubernetesResource.class));
        GenericKubernetesResourceList page=new GenericKubernetesResourceList();
        page.setMetadata(new ListMetaBuilder().withResourceVersion("42").build());
        when(scoped.list(any(ListOptions.class))).thenReturn(page);
        GenericKubernetesResource committed=new GenericKubernetesResource();
        committed.setKind("VolumeSnapshot");
        committed.setMetadata(new ObjectMetaBuilder().withUid("actual").withName("backup").withNamespace("demo")
                .addToLabels("platform.coding.com/snapshot-run",r.getId())
                .addToLabels(SnapshotCreationReceipt.INTENT,SnapshotCreationReceipt.intent(r,"VolumeSnapshot","backup")).build());
        committed.setAdditionalProperty("spec",Map.of("source",Map.of("persistentVolumeClaimName","data"),"volumeSnapshotClassName","fast"));
        committed.setAdditionalProperty("status",Map.of("readyToUse",true));
        when(named.get()).thenReturn(null,null,null,committed,committed);
        when(creation.create()).thenThrow(new KubernetesClientException("connection reset",503,null));
        when(named.watch(any(ListOptions.class),any())).thenAnswer(invocation -> {
            Watcher<GenericKubernetesResource> watcher=invocation.getArgument(1);
            watcher.eventReceived(Watcher.Action.ADDED,committed);
            return mock(Watch.class);
        });
        NamespaceableResource<GenericKubernetesResource> signer=mock();
        doReturn(signer).when(tenant).resource(committed);

        assertThat(ops.snapshot(r,plan)).isEqualTo(SnapshotAutomationOperations.SnapshotProgress.WAITING);
        assertThat(r.getSnapshotCursor()).isEqualTo("42");
        verify(creation,never()).create();
        ready.setAdditionalProperty("driver", "replaced.csi");
        assertThatThrownBy(() -> ops.snapshot(r,plan)).hasMessageContaining("与快照驱动不匹配");
        verify(creation,never()).create();
        ready.setAdditionalProperty("driver", "external.csi");
        assertThatThrownBy(() -> ops.snapshot(r,plan)).hasMessageContaining("connection reset");
        assertThat(ops.snapshot(r,plan)).isEqualTo(SnapshotAutomationOperations.SnapshotProgress.READY);
        assertThat(r.getSnapshotUid()).isEqualTo("actual");
        assertThat(ops.snapshot(r,plan)).isEqualTo(SnapshotAutomationOperations.SnapshotProgress.READY);
        verify(creation).create();
        verify(named).watch(any(ListOptions.class),any());
    }
}
