package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.StorageClassDTO;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StorageDriverReadinessTest {
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    private final NonNamespaceOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> scoped = mock();

    private RollableScalableResource<Deployment> deployment(String namespace, String name) {
        var deployments = client.apps().deployments();
        doReturn(scoped).when(deployments).inNamespace(namespace);
        RollableScalableResource<Deployment> resource = mock();
        when(scoped.withName(name)).thenReturn(resource);
        return resource;
    }

    private StorageClassDTO inspect(StorageDriverReadiness readiness, String driver) {
        var sc = new StorageClassDTO();
        sc.setProvisioner(driver);
        readiness.inspect(sc);
        return sc;
    }

    @Test
    void staleManagedClassesNeedRegistrationButOtherDriversAreNotGated() {
        var readiness = new StorageDriverReadiness(client, Set.of());
        assertThat(inspect(readiness, "nfs.csi.k8s.io").getUnavailableReason()).contains("NFS CSI", "注册");
        assertThat(inspect(readiness, "driver.longhorn.io").getUnavailableReason()).contains("Longhorn", "注册");
        assertThat(inspect(readiness, "external.csi").getUnavailableReason()).isNull();
        verifyNoInteractions(client);
    }

    @Test
    void registrationAloneCannotEnableProvisioning() {
        var readiness = new StorageDriverReadiness(client, Set.of("driver.longhorn.io"));
        var controller = deployment("longhorn-system", "csi-provisioner");
        when(controller.get())
                .thenReturn(new DeploymentBuilder().withNewSpec().withReplicas(1).endSpec()
                        .withNewStatus().withAvailableReplicas(0).endStatus().build());
        assertThat(inspect(readiness, "driver.longhorn.io").getUnavailableReason()).contains("Longhorn", "未就绪");
    }

    @Test
    void unavailableSnapshotControllerDoesNotDisableHealthyProvisioningAndReadsAreBatched() {
        var readiness = new StorageDriverReadiness(client, Set.of("nfs.csi.k8s.io"));
        var controller = deployment("kube-system", "csi-nfs-controller");
        var snapshots = deployment("kube-system", "snapshot-controller");
        when(controller.get()).thenReturn(new DeploymentBuilder().withNewSpec().withReplicas(1).endSpec()
                .withNewStatus().withAvailableReplicas(1).endStatus().build());
        when(snapshots.get()).thenReturn(null);
        for (int i = 0; i < 2; i++) {
            var sc = inspect(readiness, "nfs.csi.k8s.io");
            assertThat(sc.getUnavailableReason()).isNull();
            assertThat(sc.getSnapshotUnavailableReason()).contains("快照控制器");
        }
        verify(controller).get();
        verify(snapshots).get();
    }
}
