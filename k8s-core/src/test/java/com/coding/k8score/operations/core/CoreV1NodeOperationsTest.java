package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodePodStatDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirementsBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 验证节点资源统计中可重启初始化容器的计入规则。 */
class CoreV1NodeOperationsTest {

    private final CoreV1NodeOperations ops = new CoreV1NodeOperations(mock(KubernetesClient.class), new CoreV1NodeConverter());

    @Test
    void effectiveGpuRequestsIncludeRestartableInitAndTerminatingBoundPods() {
        String key = "deviceclass.resource.kubernetes.io/rtx";
        Container one = new ContainerBuilder().withName("app").withNewResources()
                .addToLimits(key, new Quantity("1")).endResources().build();
        Container sidecar = new ContainerBuilder(one).withName("logger").withRestartPolicy("Always").build();
        Container init = new ContainerBuilder(one).withName("init").withNewResources()
                .addToRequests(key, new Quantity("2")).endResources().build();
        Pod active = new PodBuilder().withNewMetadata().withDeletionTimestamp("2026-01-01T00:00:00Z")
                .endMetadata().withNewSpec().withNodeName("g1").withContainers(one)
                .withInitContainers(sidecar, init).endSpec().build();
        Pod done = new PodBuilder(active).withNewStatus().withPhase("Succeeded").endStatus().build();
        Pod failed = new PodBuilder(active).withNewStatus().withPhase("Failed").endStatus().build();
        Pod unbound = new PodBuilder(active).editSpec().withNodeName(null).endSpec().build();
        assertThat(ops.aggregate(List.of(active, done, failed, unbound)).getFirst().getDeviceRequests())
                .containsEntry(key, 3L);
    }

    @Test
    void nfdRequiresCompletePciEvidenceToReportCpuOnly() {
        GenericKubernetesResource report = new GenericKubernetesResource();
        ArrayList<Map<String, ?>> devices = new ArrayList<Map<String, ?>>();
        report.setAdditionalProperty("spec", Map.of("features", Map.of("instances",
                Map.of("pci.device", Map.of("elements", devices)))));
        assertThat(NfdGpuDiscovery.pciGpu(report)).isNull();
        devices.add(Map.of("attributes", Map.of("vendor", "10de", "class", "0200")));
        assertThat(NfdGpuDiscovery.pciGpu(report)).isFalse();
        devices.add(Map.of("attributes", Map.of("vendor", "8086")));
        assertThat(NfdGpuDiscovery.pciGpu(report)).isNull();
        devices.add(Map.of("attributes", Map.of("vendor", "10de", "class", "0302")));
        assertThat(NfdGpuDiscovery.pciGpu(report)).isTrue();
    }

    private Pod pod(String ns, String name, String nodeName, String cpuReq, String memReq) {
        ResourceRequirementsBuilder rr = new ResourceRequirementsBuilder().addToRequests("cpu", Quantity.parse(cpuReq));
        if (memReq != null) {
            rr.addToRequests("memory", Quantity.parse(memReq));
        }
        Container c = new ContainerBuilder().withName("c").withResources(rr.build()).build();
        return new PodBuilder()
                .withMetadata(new ObjectMetaBuilder().withNamespace(ns).withName(name).build())
                .withSpec(new PodSpecBuilder().withNodeName(nodeName).withContainers(c).build())
                .build();
    }

    @Test
    void aggregateSumsLimitsAndBuckets() {
        Pod ok = new PodBuilder()
                .withMetadata(new ObjectMetaBuilder().withNamespace("a").withName("ok").build())
                .withSpec(new PodSpecBuilder().withNodeName("n1").withContainers(new ContainerBuilder().withName("c")
                        .withResources(new ResourceRequirementsBuilder()
                                .addToLimits("cpu", new Quantity("500m")).addToLimits("memory", new Quantity("1Gi")).build())
                        .build()).build())
                .withNewStatus().withPhase("Running").endStatus().build();
        Pod bad = new PodBuilder()
                .withMetadata(new ObjectMetaBuilder().withNamespace("a").withName("bad").build())
                .withSpec(new PodSpecBuilder().withNodeName("n1").withContainers(new ContainerBuilder().withName("c")
                        .withResources(new ResourceRequirementsBuilder()
                                .addToLimits("cpu", new Quantity("1")).addToLimits("memory", new Quantity("512Mi")).build())
                        .build()).build())
                .withNewStatus().withPhase("Pending").withContainerStatuses(new ContainerStatusBuilder()
                        .withName("c").withNewState().withNewWaiting().withReason("ImagePullBackOff").endWaiting().endState().build())
                .endStatus().build();

        NodePodStatDTO n1 = ops.aggregate(List.of(ok, bad)).get(0);

        assertThat(n1.getCpuLimitMillicores()).isEqualTo(1500L);
        assertThat(n1.getMemLimitBytes()).isEqualTo(1610612736L);
        assertThat(n1.getPodRunning()).isEqualTo(1L);
        assertThat(n1.getPodPending()).isEqualTo(0L);
        assertThat(n1.getPodSucceeded()).isEqualTo(0L);
        assertThat(n1.getPodAbnormal()).isEqualTo(1L);
    }

    @Test
    void aggregate_groups_by_nodeName_and_sums_requests() {
        List<Pod> pods = List.of(
                pod("a", "p1", "n1", "200m", "128Mi"),
                pod("b", "p2", "n1", "1", null),      // 无 memory request
                pod("c", "p3", "n2", "500m", "1Gi")
        );

        List<NodePodStatDTO> stats = ops.aggregate(pods);

        assertThat(stats).hasSize(2);
        NodePodStatDTO n1 = stats.stream().filter(s -> s.getNodeName().equals("n1")).findFirst().orElseThrow();
        NodePodStatDTO n2 = stats.stream().filter(s -> s.getNodeName().equals("n2")).findFirst().orElseThrow();

        assertThat(n1.getPodCount()).isEqualTo(2L);
        assertThat(n1.getCpuRequestMillicores()).isEqualTo(1200L); // 200m + 1000m
        assertThat(n1.getMemRequestBytes()).isEqualTo(128L * 1024 * 1024);

        assertThat(n2.getPodCount()).isEqualTo(1L);
        assertThat(n2.getCpuRequestMillicores()).isEqualTo(500L);
        assertThat(n2.getMemRequestBytes()).isEqualTo(1024L * 1024 * 1024);
    }

    @Test
    void aggregate_ignores_pods_without_nodeName() {
        Pod noNode = new PodBuilder()
                .withMetadata(new ObjectMetaBuilder().withNamespace("a").withName("p0").build())
                .withSpec(new PodSpecBuilder().build()) // 无 nodeName
                .build();
        assertThat(ops.aggregate(List.of(noNode))).isEmpty();
    }
}
