package com.coding.k8score.converter.impl.workload;

import com.coding.common.models.k8s.dto.WorkloadDTO;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.coding.k8score.converter.impl.workload.WorkloadConverter.ANNOTATION_IP_ADDRS;
import static org.assertj.core.api.Assertions.assertThat;

/** 固定 IP 提取仅针对模板注解的副本，工作负载自身的元数据、缺失模板和空值沿用原语义。 */
class WorkloadTemplateMetadataTest {
    private final WorkloadConverter converter = new WorkloadConverter();

    @Test
    void extractsOnlyFromTemplateAndLeavesSourceUntouched() {
        String dual = "[\"10.0.0.7\", \"fd00::7\"]";
        Deployment deployment = new DeploymentBuilder()
                .withNewMetadata().withName("web").withNamespace("team").withUid("uid")
                .withCreationTimestamp("2026-01-01T00:00:00Z").addToLabels("team", "shop")
                .addToAnnotations(ANNOTATION_IP_ADDRS, "workload-level")
                .addNewOwnerReference().withName("parent").withKind("Example").endOwnerReference().endMetadata()
                .withNewSpec().withNewTemplate().withNewMetadata().addToAnnotations(ANNOTATION_IP_ADDRS, dual)
                .endMetadata().withNewSpec().addNewContainer().withName("web").withImage("web:v1")
                .endContainer().endSpec().endTemplate().endSpec().build();

        WorkloadDTO dto = converter.revert(deployment);
        assertThat(dto.getLabels()).containsEntry("team", "shop");
        assertThat(dto.getCreationTime()).isEqualTo("2026-01-01T00:00:00Z");
        assertThat(dto.getOwnerReferences().getFirst().getName()).isEqualTo("parent");
        assertThat(dto.getAnnotations()).containsEntry(ANNOTATION_IP_ADDRS, "workload-level");
        assertThat(dto.getPodTemplate().getStaticIps()).containsExactly("10.0.0.7", "fd00::7");
        assertThat(dto.getPodTemplate().getAnnotations()).isNull();
        assertThat(deployment.getSpec().getTemplate().getMetadata().getAnnotations())
                .containsExactlyEntriesOf(Map.of(ANNOTATION_IP_ADDRS, dual));
    }

    @Test
    void missingSpecAndMetadataKeepTheirOriginalMeaning() {
        WorkloadDTO missing = converter.revert(new Deployment());
        assertThat(missing.getKind()).isEqualTo("deployment");
        assertThat(missing.getPodTemplate()).isNull();
        assertThat(missing.getImages()).isNull();

        Deployment withoutSpec = new DeploymentBuilder().withNewSpec().withTemplate(new PodTemplateSpec())
                .endSpec().build();
        assertThat(converter.revert(withoutSpec).getPodTemplate()).isNull();

        PodTemplateSpec template = new PodTemplateSpecBuilder().withNewSpec()
                .addNewContainer().withName("web").withImage("web:v1").endContainer().endSpec().build();
        withoutSpec.getSpec().setTemplate(template);
        WorkloadDTO present = converter.revert(withoutSpec);
        assertThat(present.getImages()).containsExactly("web:v1");
        assertThat(present.getPodTemplate().getSpec().getContainers()).hasSize(1);
        assertThat(present.getPodTemplate().getAnnotations()).isNull();
        assertThat(present.getPodTemplate().getStaticIps()).isNull();
    }
}
