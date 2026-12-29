package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 可选发现证据缺失不能清空 GPU；异常响应体不能进入日志。 */
@ExtendWith(OutputCaptureExtension.class)
class GpuObservationLoggingTest {
    @ParameterizedTest
    @ValueSource(ints = {403, 404, 503})
    void optionalReportsKeepUnknownStateAndOnlyWarnOnUnexpectedFailures(int code, CapturedOutput output) {
        KubernetesClient client = mock(KubernetesClient.class);
        KubernetesClientException unavailable = new KubernetesClientException("private-report", code, null);
        when(client.genericKubernetesResources(any(CustomResourceDefinitionContext.class))).thenThrow(unavailable);
        when(client.apps()).thenThrow(unavailable);
        NodeDTO node = new NodeDTO();
        node.setName("worker");
        node.setLabels(Map.of("feature.node.kubernetes.io/example", "true"));
        NodeGpuDTO pending = new NodeGpuDTO();
        pending.setDiscovery("PENDING");
        node.setGpu(pending);
        Pod pod = new PodBuilder().withNewMetadata().withName("driver").endMetadata()
                .withNewSpec().withNodeName("worker").endSpec()
                .withNewStatus().withPhase("Running")
                .addNewContainerStatus().withName("nvidia-driver-ctr").withReady(true).endContainerStatus()
                .endStatus().build();

        NfdGpuDiscovery.complete(client, List.of(node));
        GpuPodInventory.observeOperands(client, List.of(pod), List.of());

        assertThat(node.getGpu()).isSameAs(pending);
        assertThat(node.getGpu().getDiscovery()).isEqualTo("PENDING");
        assertThat(output.getAll()).doesNotContain("private-report");
        if (code == 503) {
            assertThat(output.getAll()).contains("NodeFeature", "DaemonSet", "503");
        } else {
            assertThat(output.getAll()).doesNotContain("NodeFeature", "DaemonSet");
        }
    }
}
