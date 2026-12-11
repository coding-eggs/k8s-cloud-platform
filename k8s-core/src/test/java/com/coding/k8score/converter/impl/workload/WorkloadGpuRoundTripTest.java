package com.coding.k8score.converter.impl.workload;

import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class WorkloadGpuRoundTripTest {
    @Test
    void restartableInitContributesToApplicationPhaseAfterEditing() {
        String gpu = "nvidia.com/gpu";
        var worker = new ContainerBuilder().withName("worker").withNewResources()
                .addToLimits(gpu, new Quantity("2")).endResources().build();
        var sidecar = new ContainerBuilder().withName("stream").withRestartPolicy("Always")
                .withNewResources().addToLimits(gpu, new Quantity("1")).endResources().build();
        var original = new DeploymentBuilder().withNewMetadata().withName("worker").endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().withContainers(worker).withInitContainers(sidecar)
                .endSpec().endTemplate().endSpec().build();
        var converter = new WorkloadConverter();
        var dto = converter.revert(original);
        assertThat(dto.getPodTemplate().getSpec().getInitContainers().getFirst().getRestartPolicy()).isEqualTo("Always");
        dto.getPodTemplate().getSpec().getContainers().getFirst().setImage("updated");
        var spec = converter.convertDeployment(dto).getSpec().getTemplate().getSpec();
        assertThat(spec.getInitContainers().getFirst().getRestartPolicy()).isEqualTo("Always");
        var pod = new io.fabric8.kubernetes.api.model.PodBuilder().withSpec(spec).build();
        assertThat(com.coding.k8score.operations.core.GpuScheduling.requests(pod)).containsEntry(gpu, 3L);
    }

    @Test
    void legacyNoGpuAndNativeSharedResourcesSurviveOtherEdits() {
        var c = new ContainerBuilder().withName("worker").withImage("example/app:1")
                .withNewResources().addToLimits("nvidia.com/gpu",new Quantity("0"))
                .addToRequests("nvidia.com/gpu",new Quantity("0"))
                .addToLimits("nvidia.com/gpu.shared",new Quantity("3"))
                .addToRequests("example.com/fpga",new Quantity("2")).endResources().build();
        var deployment = new DeploymentBuilder().withNewMetadata().withName("web").endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().withContainers(c)
                .endSpec().endTemplate().endSpec().build();
        var converter = new WorkloadConverter();
        var dto = converter.revert(deployment);
        var resources = dto.getPodTemplate().getSpec().getContainers().getFirst().getResources();
        assertThat(resources.getLimits()).doesNotContainKey("nvidia.com/gpu");
        assertThat(resources.getRequests()).doesNotContainKey("nvidia.com/gpu");
        resources.getLimits().put("cpu",new BigDecimal("0.5"));
        var nativeValues = converter.convertDeployment(dto).getSpec().getTemplate().getSpec()
                .getContainers().getFirst().getResources();
        assertThat(nativeValues.getLimits().get("cpu").getNumericalAmount()).isEqualByComparingTo("0.5");
        assertThat(nativeValues.getLimits().get("nvidia.com/gpu.shared").getNumericalAmount()).isEqualByComparingTo("3");
        assertThat(nativeValues.getRequests().get("example.com/fpga").getNumericalAmount()).isEqualByComparingTo("2");
    }
}
