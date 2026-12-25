package com.coding.k8score.converter.impl.workload;

import com.coding.common.models.k8s.dto.ResourcesDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.k8score.operations.core.GpuScheduling;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证工作负载往返转换中 GPU 请求与初始化容器的处理。 */
class WorkloadGpuRoundTripTest {
    @Test
    void restartableInitContributesToApplicationPhaseAfterEditing() {
        String gpu = "deviceclass.resource.kubernetes.io/rtx-4090-24gb";
        Container worker = new ContainerBuilder().withName("worker").withNewResources()
                .addToLimits(gpu, new Quantity("2")).endResources().build();
        Container sidecar = new ContainerBuilder().withName("stream").withRestartPolicy("Always")
                .withNewResources().addToLimits(gpu, new Quantity("1")).endResources().build();
        Deployment original = new DeploymentBuilder().withNewMetadata().withName("worker").endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().withContainers(worker).withInitContainers(sidecar)
                .endSpec().endTemplate().endSpec().build();
        WorkloadConverter converter = new WorkloadConverter();
        WorkloadDTO dto = converter.revert(original);
        assertThat(dto.getPodTemplate().getSpec().getInitContainers().getFirst().getRestartPolicy()).isEqualTo("Always");
        dto.getPodTemplate().getSpec().getContainers().getFirst().setImage("updated");
        PodSpec spec = converter.convertDeployment(dto).getSpec().getTemplate().getSpec();
        assertThat(spec.getInitContainers().getFirst().getRestartPolicy()).isEqualTo("Always");
        Pod pod = new PodBuilder().withSpec(spec).build();
        assertThat(GpuScheduling.requests(pod)).containsEntry(gpu, 3L);
    }

    @Test
    void draAndOtherResourcesSurviveEdits() {
        Container c = new ContainerBuilder().withName("worker").withImage("example/app:1")
                .withNewResources().addToLimits("deviceclass.resource.kubernetes.io/rtx-4090-24gb",new Quantity("1"))
                .addToLimits("example.com/codec",new Quantity("3"))
                .addToRequests("example.com/fpga",new Quantity("2")).endResources().build();
        Deployment deployment = new DeploymentBuilder().withNewMetadata().withName("web").endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().withContainers(c)
                .endSpec().endTemplate().endSpec().build();
        WorkloadConverter converter = new WorkloadConverter();
        WorkloadDTO dto = converter.revert(deployment);
        ResourcesDTO resources = dto.getPodTemplate().getSpec().getContainers().getFirst().getResources();
        assertThat(resources.getLimits()).containsEntry("deviceclass.resource.kubernetes.io/rtx-4090-24gb",BigDecimal.ONE);
        resources.getLimits().put("cpu",new BigDecimal("0.5"));
        ResourceRequirements nativeValues = converter.convertDeployment(dto).getSpec().getTemplate().getSpec()
                .getContainers().getFirst().getResources();
        assertThat(nativeValues.getLimits().get("cpu").getNumericalAmount()).isEqualByComparingTo("0.5");
        assertThat(nativeValues.getLimits().get("example.com/codec").getNumericalAmount()).isEqualByComparingTo("3");
        assertThat(nativeValues.getRequests().get("example.com/fpga").getNumericalAmount()).isEqualByComparingTo("2");
    }
}
