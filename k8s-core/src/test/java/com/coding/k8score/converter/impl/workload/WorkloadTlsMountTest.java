package com.coding.k8score.converter.impl.workload;

import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.VolumeBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkloadTlsMountTest {
    @Test void onlyTargetContainerReceivesTheEntireReadOnlySecret() {
        var volume = new VolumeBuilder().withName("tls-web").withNewSecret().withSecretName("web-tls")
                .endSecret().build();
        var server = new ContainerBuilder().withName("web").addNewVolumeMount().withName("tls-web")
                .withReadOnly(true).withMountPath("/etc/tls").endVolumeMount().build();
        var original = new DeploymentBuilder().withNewMetadata().withName("web").endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().withVolumes(volume)
                .withContainers(server, new ContainerBuilder().withName("other").build())
                .endSpec().endTemplate().endSpec().build();
        var converter = new WorkloadConverter();
        var dto = converter.revert(original);
        assertThat(dto.getPodTemplate().getSpec().getVolumes().getFirst().getType()).isEqualTo("secret");
        var spec = converter.convertDeployment(dto).getSpec().getTemplate().getSpec();
        var target = spec.getContainers().getFirst().getVolumeMounts().getFirst();
        assertThat(target.getReadOnly()).isTrue();
        assertThat(target.getSubPath()).isNullOrEmpty();
        assertThat(target.getMountPath()).isEqualTo("/etc/tls");
        assertThat(target.getName()).isEqualTo(spec.getVolumes().getFirst().getName());
        assertThat(spec.getVolumes().getFirst().getSecret().getSecretName()).isEqualTo("web-tls");
        assertThat(spec.getVolumes().getFirst().getSecret().getItems()).isNullOrEmpty();
        assertThat(spec.getContainers().getLast().getVolumeMounts()).isEmpty();
    }
}
