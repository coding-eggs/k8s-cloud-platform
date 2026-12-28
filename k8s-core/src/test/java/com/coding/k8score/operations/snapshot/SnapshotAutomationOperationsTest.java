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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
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
    GenericKubernetesResource source(String mode) {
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
        content.setAdditionalProperty("spec",Map.of("driver","external.csi","sourceVolumeMode",mode,"volumeSnapshotRef",
                Map.of("name","backup","namespace","demo","uid","source")));
        Resource<GenericKubernetesResource> linked=mock();
        MixedOperation<GenericKubernetesResource,GenericKubernetesResourceList,Resource<GenericKubernetesResource>> contents=mock();
        when(admin.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(contents);
        doReturn(linked).when(contents).withName("content");
        when(linked.get()).thenReturn(content);
        return snap;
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

    /** 正常创建已返回 UID。复查时不经过创建回执的事件回放分支。 */
    private PersistentVolumeClaim existingClaim(SnapshotRun run, String phase) {
        run.setPvcUid("pvc");
        PersistentVolumeClaim live = new PersistentVolumeClaimBuilder()
                .withNewMetadata().withName("sv-123").withUid("pvc")
                .addToLabels("platform.coding.com/snapshot-run", run.getId()).endMetadata()
                .withNewSpec().withVolumeMode("Filesystem").withStorageClassName("delayed")
                .withAccessModes("ReadWriteOnce").withNewResources().addToRequests("storage", new Quantity("1Gi"))
                .endResources().withNewDataSource().withKind("VolumeSnapshot").withApiGroup("snapshot.storage.k8s.io")
                .withName("backup").endDataSource().endSpec()
                .withNewStatus().withPhase(phase).endStatus().build();
        Resource<PersistentVolumeClaim> resource = mock();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> scope = claims();
        doReturn(resource).when(scope).withName("sv-123");
        when(resource.get()).thenReturn(live);
        return live;
    }

    /** 使用真实读取模板，只替换集群返回的资源状态。 */
    private Pod existingReader(SnapshotRun run) {
        source("Filesystem");
        existingClaim(run, "Bound");
        run.setPodUid("reader-uid");
        Pod pod = ops.readerPod(run, "image");
        pod.getMetadata().setUid(run.getPodUid());
        pod.setStatus(new PodStatusBuilder().withPhase("Succeeded")
                .addNewContainerStatus().withName("reader").withNewState().withNewTerminated().withExitCode(0)
                .endTerminated().endState().endContainerStatus().build());
        PodResource resource = mock();
        NonNamespaceOperation<Pod, PodList, PodResource> scope = pods();
        doReturn(resource).when(scope).withName("sv-123");
        when(resource.get()).thenReturn(pod);
        return pod;
    }

    private void rejectChangedReader(Consumer<PodSpec> change) {
        SnapshotRun run = run();
        Pod pod = existingReader(run);
        change.accept(pod.getSpec());
        // 仅有同一个 UID、成功阶段和零退出码，不能证明读过目标卷。
        assertThatThrownBy(() -> ops.verify(run, "image")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("挂载").hasMessageContaining("命令");
    }

    @Test void refusesSuccessWhenTheReaderMountPathChanged() {
        rejectChangedReader(spec -> spec.getContainers().getFirst().getVolumeMounts().getFirst().setMountPath("/other"));
    }

    @Test void refusesSuccessWhenTheVolumePointsToAnotherClaim() {
        rejectChangedReader(spec -> spec.getVolumes().getFirst().getPersistentVolumeClaim().setClaimName("other"));
    }

    @Test void refusesSuccessWhenTheVolumeIsWritable() {
        rejectChangedReader(spec -> spec.getVolumes().getFirst().getPersistentVolumeClaim().setReadOnly(false));
    }

    @Test void refusesSuccessWhenTheReaderMountIsWritable() {
        rejectChangedReader(spec -> spec.getContainers().getFirst().getVolumeMounts().getFirst().setReadOnly(false));
    }

    @Test void refusesSuccessWhenTheMountIsNotTheRestoredRoot() {
        rejectChangedReader(spec -> spec.getContainers().getFirst().getVolumeMounts().getFirst().setSubPath("other"));
    }

    @Test void refusesSuccessWhenAnExpressionSelectsASubdirectory() {
        rejectChangedReader(spec -> spec.getContainers().getFirst().getVolumeMounts().getFirst().setSubPathExpr("$(DIR)"));
    }

    @Test void refusesSuccessIfTheReaderAllowsAutomaticServiceAccountTokenMounts() {
        rejectChangedReader(spec -> spec.setAutomountServiceAccountToken(true));
    }

    @Test void refusesSuccessWhenTheReaderCommandChanged() {
        rejectChangedReader(spec -> spec.getContainers().getFirst().setCommand(List.of("true")));
    }

    @Test void finalObservationAlsoChecksTheLiveReaderAndAcceptsALateSuccess() {
        SnapshotRun run = run();
        Pod pod = existingReader(run);
        pod.getStatus().setPhase("Running");
        assertThat(ops.verify(run, "image", true)).isFalse();
        pod.getStatus().setPhase("Succeeded");
        assertThat(ops.verify(run, "image", true)).isTrue();
        pod.getSpec().getContainers().getFirst().getVolumeMounts().getFirst().setName("other");
        assertThatThrownBy(() -> ops.verify(run, "image", true)).hasMessageContaining("挂载");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lostClaimFailsBeforeAccessingPodsEvenDuringFinalObservation(boolean observeOnly) {
        source("Filesystem");
        SnapshotRun run = run();
        existingClaim(run, "Lost");
        run.setPodCursor("43");
        NonNamespaceOperation<Pod, PodList, PodResource> scope = pods();
        PodResource named = mock();
        PodResource creation = mock();
        doReturn(named).when(scope).withName("sv-123");
        doReturn(creation).when(scope).resource(any(Pod.class));
        Pod pod = ops.readerPod(run, "image");
        pod.getMetadata().setUid("reader-uid");
        when(creation.create()).thenReturn(pod);
        NamespaceableResource<Pod> patch = mock();
        doReturn(patch).when(tenant).resource(pod);
        assertThatThrownBy(() -> ops.verify(run, "image", observeOnly)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PVC").hasMessageContaining("Lost");
        verify(scope, never()).withName("sv-123");
        verify(creation, never()).create();
    }

    @Test void changedUidTakesPrecedenceOverLostAndCannotBeClaimedForCleanup() {
        source("Filesystem");
        SnapshotRun run = run();
        existingClaim(run, "Lost").getMetadata().setUid("replacement");
        assertThatThrownBy(() -> ops.verify(run, "image")).isInstanceOf(SnapshotAutomationOperations.UnprovenIdentity.class);
        assertThat(run.getPvcUid()).isEqualTo("pvc");
        verify(tenant, never()).pods();
    }

    @Test void missingClaimDuringFinalObservationNeverCapturesACursorOrCreates() {
        source("Filesystem");
        SnapshotRun run = run();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> scope = claims();
        Resource<PersistentVolumeClaim> named = mock();
        doReturn(named).when(scope).withName("sv-123");
        assertThat(ops.verify(run, "image", true)).isFalse();
        assertThat(run.getPvcCursor()).isNull();
        verify(scope, never()).list(any(ListOptions.class));
        verify(scope, never()).resource(any(PersistentVolumeClaim.class));
        verify(tenant, never()).pods();
    }

    @Test void missingReaderDuringFinalObservationCannotCreateEvenWithACursor() {
        source("Filesystem");
        SnapshotRun run = run();
        existingClaim(run, "Pending");
        run.setPodCursor("43");
        NonNamespaceOperation<Pod, PodList, PodResource> scope = pods();
        PodResource named = mock();
        doReturn(named).when(scope).withName("sv-123");
        assertThat(ops.verify(run, "image", true)).isFalse();
        verify(scope, never()).resource(any(Pod.class));
        verify(scope, never()).list(any(ListOptions.class));
    }

    @Test void changedSnapshotOrContentIsRejectedBeforeAnyVolumeAccess() {
        GenericKubernetesResource snapshot = source("Filesystem");
        SnapshotRun run = run();
        snapshot.getMetadata().setUid("other");
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("UID");
        snapshot.getMetadata().setUid("source");
        snapshot.setAdditionalProperty("status", Map.of("readyToUse", false));
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("未就绪");
        snapshot.setAdditionalProperty("status", Map.of("readyToUse", true));
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("尚未绑定");
        // 即使快照 UID 和任务一致，也要独立比对快照内容中绑定的 UID。
        run.setSnapshotUid("replacement");
        snapshot.getMetadata().setUid("replacement");
        snapshot.setAdditionalProperty("status", Map.of("readyToUse", true, "boundVolumeSnapshotContentName", "content"));
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("归属");
        verify(tenant, never()).persistentVolumeClaims();
    }

    /** 先保存空列表版本，下一轮才创建。Pending 卷允许进入读取 Pod 的准备阶段。 */
    @Test void verificationPersistsEachCursorBeforeCreationAndUsesTheRequestedRestoreSpec() {
        GenericKubernetesResource snapshot = source("Filesystem");
        snapshot.setAdditionalProperty("status", Map.of("readyToUse", true, "restoreSize", "1Gi",
                "boundVolumeSnapshotContentName", "content"));
        SnapshotRun run = run();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> scope = claims();
        Resource<PersistentVolumeClaim> named = mock();
        Resource<PersistentVolumeClaim> creation = mock();
        doReturn(named).when(scope).withName("sv-123");
        when(scope.list(any(ListOptions.class))).thenReturn(new PersistentVolumeClaimListBuilder()
                .withNewMetadata().withResourceVersion("42").endMetadata().build());
        assertThat(ops.verify(run, "image")).isFalse();
        assertThat(run.getPvcCursor()).isEqualTo("42");
        verify(scope, never()).resource(any(PersistentVolumeClaim.class));
        verify(tenant, never()).pods();

        NonNamespaceOperation<StorageClass, StorageClassList, Resource<StorageClass>> classes =
                admin.storage().v1().storageClasses();
        Resource<StorageClass> driver = mock();
        doReturn(driver).when(classes).withName("delayed");
        when(driver.get()).thenReturn(new StorageClassBuilder().withProvisioner("changed.csi").build(),
                new StorageClassBuilder().withProvisioner("external.csi").build());
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("与快照驱动不匹配");
        run.setSize("1Mi");
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("容量");
        verify(scope, never()).resource(any(PersistentVolumeClaim.class));
        run.setSize("1Gi");
        ArgumentCaptor<PersistentVolumeClaim> claim = ArgumentCaptor.forClass(PersistentVolumeClaim.class);
        doReturn(creation).when(scope).resource(claim.capture());
        when(creation.create()).thenAnswer(invocation -> new PersistentVolumeClaimBuilder(claim.getValue())
                .editMetadata().withUid("pvc").endMetadata().withNewStatus().withPhase("Pending").endStatus().build());
        NamespaceableResource<PersistentVolumeClaim> patch = mock();
        doReturn(patch).when(tenant).resource(any(PersistentVolumeClaim.class));
        NonNamespaceOperation<Pod, PodList, PodResource> pods = pods();
        PodResource pod = mock();
        doReturn(pod).when(pods).withName("sv-123");
        when(pods.list(any(ListOptions.class))).thenReturn(new PodListBuilder()
                .withNewMetadata().withResourceVersion("43").endMetadata().build());

        assertThat(ops.verify(run, "image")).isFalse();
        verify(creation).create();
        assertThat(run.getPvcUid()).isEqualTo("pvc");
        assertThat(run.getPodCursor()).isEqualTo("43");
        verify(pods, never()).resource(any(Pod.class));
        PersistentVolumeClaimSpec spec = claim.getValue().getSpec();
        assertThat(spec.getDataSource().getName()).isEqualTo("backup");
        assertThat(spec.getDataSource().getKind()).isEqualTo("VolumeSnapshot");
        assertThat(spec.getDataSource().getApiGroup()).isEqualTo("snapshot.storage.k8s.io");
        assertThat(spec.getAccessModes()).containsExactly("ReadWriteOnce");
        assertThat(spec.getStorageClassName()).isEqualTo("delayed");
        assertThat(spec.getVolumeMode()).isEqualTo("Filesystem");
        assertThat(spec.getResources().getRequests().get("storage")).isEqualTo(new Quantity("1Gi"));
    }

    @Test void pendingAndFailedMessagesNeverExposePodOrSchedulerDiagnostics() {
        SnapshotRun run = run();
        Pod pod = existingReader(run);
        pod.setStatus(new PodStatusBuilder().withPhase("Pending")
                .addNewCondition().withType("PodScheduled").withStatus("False")
                .withReason("Unschedulable").withMessage("private scheduler detail").endCondition().build());
        assertThat(ops.verify(run, "image")).isFalse();
        assertThat(run.getMessage()).contains("调度").doesNotContain("private");

        // 容器已经给出等待原因时，优先展示镜像问题，忽略原始事件详情。
        pod.getStatus().setContainerStatuses(List.of(new ContainerStatusBuilder().withName("reader").withNewState()
                .withNewWaiting().withReason("ImagePullBackOff").withMessage("private registry detail")
                .endWaiting().endState().build()));
        assertThat(ops.verify(run, "image")).isFalse();
        assertThat(run.getMessage()).contains("镜像").doesNotContain("private");
        pod.getStatus().getContainerStatuses().getFirst().getState().getWaiting().setReason("private reason");
        assertThat(ops.verify(run, "image")).isFalse();
        assertThat(run.getMessage()).doesNotContain("private");

        pod.getStatus().setPhase("Failed");
        pod.getStatus().setMessage("private pod detail");
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("Pod")
                .hasMessageNotContaining("private");
    }

    @Test void readerExitKeepsTheCodeButDropsUntrustedDetails() {
        SnapshotRun run = run();
        Pod pod = existingReader(run);
        ContainerStateTerminated exit = pod.getStatus().getContainerStatuses().getFirst().getState().getTerminated();
        exit.setExitCode(37);
        exit.setReason("private runtime detail");
        assertThatThrownBy(() -> ops.verify(run, "image")).hasMessageContaining("退出码 37")
                .hasMessageNotContaining("private");
    }

    @Test void cleanupWaitsForPodDeletionAndLeavesReplacementPvcAlone() {
        SnapshotRun r=run(); r.setPodUid("pod"); r.setPvcUid("pvc");
        Pod deleting=ops.readerPod(r,"image");
        deleting.getMetadata().setUid("pod"); deleting.getMetadata().setDeletionTimestamp("2026-12-09T00:00:00Z");
        PodResource pod=mock();
        NonNamespaceOperation<Pod, PodList, PodResource> pods=pods();
        doReturn(pod).when(pods).withName("sv-123");
        // 第一次仍能查到删除中的 Pod，下一轮确认已经消失。
        when(pod.get()).thenReturn(deleting).thenReturn(null);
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

    /** 计划快照报错只返回固定提示，避免驱动原文进入失败通知。 */
    @Test void snapshotDriverErrorDoesNotBecomeTheRunMessage() {
        SnapshotRun run = run();
        SnapshotPlan plan = new SnapshotPlan();
        plan.setClassName("fast");
        plan.setPvcName("data");
        plan.setPvcUid("pvc");
        GenericKubernetesResource snapshot = source("Filesystem");
        snapshot.getMetadata().setLabels(Map.of("platform.coding.com/snapshot-run", run.getId()));
        snapshot.setAdditionalProperty("spec", Map.of("source", Map.of("persistentVolumeClaimName", "data"),
                "volumeSnapshotClassName", "fast"));
        snapshot.setAdditionalProperty("status", Map.of("readyToUse", false,
                "error", Map.of("message", "private storage endpoint")));
        Resource<PersistentVolumeClaim> claim = mock();
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> scope = claims();
        doReturn(claim).when(scope).withName("data");
        when(claim.get()).thenReturn(new PersistentVolumeClaimBuilder()
                .withNewMetadata().withUid("pvc").endMetadata().withNewStatus().withPhase("Bound").endStatus().build());

        assertThatThrownBy(() -> ops.snapshot(run, plan)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("驱动").hasMessageNotContaining("private");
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
