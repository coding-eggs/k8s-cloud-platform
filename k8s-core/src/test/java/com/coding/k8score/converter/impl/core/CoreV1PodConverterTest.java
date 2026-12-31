package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.PodContainerDTO;
import com.coding.common.models.k8s.dto.PodDTO;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过 Pod 读取入口核对容器状态归属、异常去重和展示顺序。 */
class CoreV1PodConverterTest {
    private final CoreV1PodConverter converter = new CoreV1PodConverter();

    @Test
    void keepsContainerOrderAndSeparateStatusMaps() {
        Pod pod = new PodBuilder().withNewSpec()
                .addNewContainer().withName("main").endContainer()
                .addNewContainer().withName("side").endContainer()
                .addNewInitContainer().withName("init").endInitContainer()
                .endSpec().withNewStatus()
                .addNewContainerStatus().withName("side").withRestartCount(4)
                .withNewState().withNewRunning().endRunning().endState().endContainerStatus()
                .addNewContainerStatus().withName("main").withRestartCount(7).endContainerStatus()
                .addNewContainerStatus().withName("main").withRestartCount(2)
                .withNewState().withNewWaiting().withReason("BackOff").withMessage("retry")
                .endWaiting().endState().endContainerStatus()
                .addNewInitContainerStatus().withName("init").withRestartCount(1)
                .withNewState().withNewTerminated().withReason("Completed").endTerminated()
                .endState().endInitContainerStatus()
                .endStatus().build();

        PodDTO dto = converter.revert(pod);

        assertThat(dto.getContainers()).containsExactly("main", "side");
        assertThat(dto.getContainerDetails()).extracting(PodContainerDTO::getState)
                .containsExactly("Waiting", "Running", "Terminated");
        assertThat(dto.getContainerDetails()).extracting(PodContainerDTO::getInit).containsExactly(false, false, true);
        assertThat(dto.getRestarts()).isEqualTo(7);
        assertThat(dto.getStatusReason()).isEqualTo("[main] BackOff: retry");
    }

    @Test
    void deduplicatesOnlyRenderedConditionsBeforeContainerFailures() {
        Pod pod = new PodBuilder().withNewSpec().addNewContainer().withName("web").endContainer().endSpec()
                .withNewStatus()
                .addNewCondition().withType("Healthy").withStatus("True").endCondition()
                .addNewCondition().withType("Ready").withReason("Pending").withMessage("wait").endCondition()
                .addNewCondition().withType("Other").withReason("Pending").withMessage("wait").endCondition()
                .addNewContainerStatus().withName("web").withNewState().withNewTerminated().withReason("Error")
                .endTerminated().endState().endContainerStatus().endStatus().build();
        assertThat(converter.revert(pod).getStatusReason()).isEqualTo("Ready Pending: wait\n[web] Error");
    }

    @Test
    void keepsSpecWithoutInventingRuntimeState() {
        Pod pod = new PodBuilder().withNewSpec().addNewContainer().withName("web").withImage("web:2")
                .endContainer().endSpec().build();
        PodDTO dto = converter.revert(pod);
        assertThat(dto.getContainerDetails()).singleElement().satisfies(detail -> {
            assertThat(detail.getImage()).isEqualTo("web:2");
            assertThat(detail.getState()).isNull();
            assertThat(detail.getRestartCount()).isNull();
        });
    }
}
