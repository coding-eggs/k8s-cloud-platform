package com.coding.k8score.converter.impl.workload;

import com.coding.common.models.k8s.dto.WorkloadDTO;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证证书卷只挂载到指定容器的约束。 */
class WorkloadTlsMountTest {
    @Test void onlyTargetContainerReceivesTheEntireReadOnlySecret() {
        Volume volume = new VolumeBuilder().withName("tls-web").withNewSecret().withSecretName("web-tls")
                .endSecret().build();
        Container server = new ContainerBuilder().withName("web").addNewVolumeMount().withName("tls-web")
                .withReadOnly(true).withMountPath("/etc/tls").endVolumeMount().build();
        Deployment original = new DeploymentBuilder().withNewMetadata().withName("web").endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().withVolumes(volume)
                .withContainers(server, new ContainerBuilder().withName("other").build())
                .endSpec().endTemplate().endSpec().build();
        WorkloadConverter converter = new WorkloadConverter();
        WorkloadDTO dto = converter.revert(original);
        assertThat(dto.getPodTemplate().getSpec().getVolumes().getFirst().getType()).isEqualTo("secret");
        PodSpec spec = converter.convertDeployment(dto).getSpec().getTemplate().getSpec();
        VolumeMount target = spec.getContainers().getFirst().getVolumeMounts().getFirst();
        assertThat(target.getReadOnly()).isTrue();
        assertThat(target.getSubPath()).isNullOrEmpty();
        assertThat(target.getMountPath()).isEqualTo("/etc/tls");
        assertThat(target.getName()).isEqualTo(spec.getVolumes().getFirst().getName());
        assertThat(spec.getVolumes().getFirst().getSecret().getSecretName()).isEqualTo("web-tls");
        assertThat(spec.getVolumes().getFirst().getSecret().getItems()).isNullOrEmpty();
        assertThat(spec.getContainers().getLast().getVolumeMounts()).isEmpty();
    }
}
