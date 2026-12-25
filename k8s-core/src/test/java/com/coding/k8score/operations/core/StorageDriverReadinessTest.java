package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.StorageClassDTO;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证存储类与驱动注册、就绪情况的关系。 */
class StorageDriverReadinessTest {
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    private final NonNamespaceOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> scoped = mock();

    private RollableScalableResource<Deployment> deployment(String namespace, String name) {
        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deployments =
                client.apps().deployments();
        doReturn(scoped).when(deployments).inNamespace(namespace);
        RollableScalableResource<Deployment> resource = mock();
        when(scoped.withName(name)).thenReturn(resource);
        return resource;
    }

    private StorageClassDTO inspect(StorageDriverReadiness readiness, String driver) {
        StorageClassDTO sc = new StorageClassDTO();
        sc.setProvisioner(driver);
        readiness.inspect(sc);
        return sc;
    }

    private static Deployment replicas(int desired, Integer available) {
        return new DeploymentBuilder().withNewSpec().withReplicas(desired).endSpec()
                .withNewStatus().withAvailableReplicas(available).endStatus().build();
    }

    @Test
    void staleManagedClassesNeedRegistrationButOtherDriversAreNotGated() {
        StorageDriverReadiness readiness = new StorageDriverReadiness(client, Set.of());
        assertThat(inspect(readiness, "nfs.csi.k8s.io").getUnavailableReason()).contains("NFS CSI", "注册");
        assertThat(inspect(readiness, "driver.longhorn.io").getUnavailableReason()).contains("Longhorn", "注册");
        assertThat(inspect(readiness, "external.csi").getUnavailableReason()).isNull();
        verifyNoInteractions(client);
    }

    @Test
    void registrationAloneCannotEnableProvisioning() {
        StorageDriverReadiness readiness = new StorageDriverReadiness(client, Set.of("driver.longhorn.io"));
        RollableScalableResource<Deployment> controller = deployment("longhorn-system", "csi-provisioner");
        when(controller.get())
                .thenReturn(new DeploymentBuilder().withNewSpec().withReplicas(1).endSpec()
                        .withNewStatus().withAvailableReplicas(0).endStatus().build());
        assertThat(inspect(readiness, "driver.longhorn.io").getUnavailableReason()).contains("Longhorn", "未就绪");
    }

    @Test
    void partialProvisionerAndSnapshotControllerRemainUsableWithSeparateWarnings() {
        StorageDriverReadiness readiness = new StorageDriverReadiness(client, Set.of("nfs.csi.k8s.io"));
        RollableScalableResource<Deployment> controller = deployment("kube-system", "csi-nfs-controller");
        RollableScalableResource<Deployment> snapshots = deployment("kube-system", "snapshot-controller");
        when(controller.get()).thenReturn(replicas(2, 1));
        when(snapshots.get()).thenReturn(replicas(3, 2));
        for (int i = 0; i < 2; i++) {
            StorageClassDTO sc = inspect(readiness, "nfs.csi.k8s.io");
            assertThat(sc.getUnavailableReason()).isNull();
            assertThat(sc.getSnapshotUnavailableReason()).isNull();
            assertThat(sc.getWarning()).contains("NFS CSI 卷供应控制器", "部分就绪（1/2）", "仍可使用");
            assertThat(sc.getSnapshotWarning()).contains("NFS CSI 快照控制器", "部分就绪（2/3）", "仍可使用");
        }
        verify(controller).get();
        verify(snapshots).get();
    }

    @Test
    void longhornUsesItsOwnControllersAndDoesNotWarnOnSurplusReplicas() {
        RollableScalableResource<Deployment> controller = deployment("longhorn-system", "csi-provisioner");
        RollableScalableResource<Deployment> snapshots = deployment("longhorn-system", "csi-snapshotter");
        when(controller.get()).thenReturn(replicas(2, 3), replicas(3, 1));
        when(snapshots.get()).thenReturn(replicas(2, 1), replicas(2, 0));
        StorageClassDTO sc =
                inspect(new StorageDriverReadiness(client, Set.of("driver.longhorn.io")), "driver.longhorn.io");
        assertThat(sc.getUnavailableReason()).isNull();
        assertThat(sc.getWarning()).isNull();
        assertThat(sc.getSnapshotUnavailableReason()).isNull();
        assertThat(sc.getSnapshotWarning()).contains("Longhorn 快照控制器", "1/2");

        StorageClassDTO next =
                inspect(new StorageDriverReadiness(client, Set.of("driver.longhorn.io")), "driver.longhorn.io");
        assertThat(next.getUnavailableReason()).isNull();
        assertThat(next.getWarning()).contains("Longhorn 卷供应控制器", "1/3");
        assertThat(next.getSnapshotUnavailableReason()).contains("快照控制器未就绪");
        assertThat(next.getSnapshotWarning()).isNull();
    }

    @Test
    void zeroDesiredDeletingAndUnknownControllersRemainBlocked() {
        RollableScalableResource<Deployment> controller = deployment("kube-system", "csi-nfs-controller");
        Deployment deleting = new DeploymentBuilder(replicas(2, 1)).withNewMetadata()
                .withDeletionTimestamp("2026-10-10T12:00:00Z").endMetadata().build();
        when(controller.get()).thenReturn(replicas(0, 1), deleting, replicas(2, null), new Deployment())
                .thenThrow(new IllegalStateException("offline"));
        for (int i = 0; i < 5; i++) {
            StorageClassDTO sc =
                    inspect(new StorageDriverReadiness(client, Set.of("nfs.csi.k8s.io")), "nfs.csi.k8s.io");
            assertThat(sc.getUnavailableReason()).contains("NFS CSI", "卷供应控制器");
            assertThat(sc.getWarning()).isNull();
        }
    }

    @Test
    void unavailableSnapshotControllerDoesNotDisableHealthyProvisioningAndReadsAreBatched() {
        StorageDriverReadiness readiness = new StorageDriverReadiness(client, Set.of("nfs.csi.k8s.io"));
        RollableScalableResource<Deployment> controller = deployment("kube-system", "csi-nfs-controller");
        RollableScalableResource<Deployment> snapshots = deployment("kube-system", "snapshot-controller");
        when(controller.get()).thenReturn(new DeploymentBuilder().withNewSpec().withReplicas(1).endSpec()
                .withNewStatus().withAvailableReplicas(1).endStatus().build());
        when(snapshots.get()).thenReturn(null);
        for (int i = 0; i < 2; i++) {
            StorageClassDTO sc = inspect(readiness, "nfs.csi.k8s.io");
            assertThat(sc.getUnavailableReason()).isNull();
            assertThat(sc.getSnapshotUnavailableReason()).contains("快照控制器");
            assertThat(sc.getWarning()).isNull();
            assertThat(sc.getSnapshotWarning()).isNull();
        }
        verify(controller).get();
        verify(snapshots).get();
    }
}
