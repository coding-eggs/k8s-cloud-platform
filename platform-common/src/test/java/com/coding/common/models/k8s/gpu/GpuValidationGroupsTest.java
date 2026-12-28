package com.coding.common.models.k8s.gpu;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证设备分组及空闲代表设备的选择。 */
class GpuValidationGroupsTest {
    private static final String ADMIN = "platform.node-restriction.kubernetes.io/gpu-";
    private static final String PRODUCT = "nvidia.com/gpu.product";
    private static final String KEY = "deviceclass.resource.kubernetes.io/nvidia-a100-sxm4-40gb";
    private static final String A100 = "NVIDIA-A100-SXM4-40GB";

    private NodeDTO node(String name) {
        NodeDTO node = new NodeDTO();
        node.setName(name);
        node.setStatus("True");
        node.setOs("linux");
        node.setOsImage("Ubuntu 22.04.5 LTS");
        node.setArch("amd64");
        node.setKubeletVersion("v1.37.4");
        node.setKernelVersion("5.15.0-140-generic");
        node.setContainerRuntimeVersion("containerd://2.2.1");
        node.setLabels(new HashMap<>(Map.of(ADMIN + "pool", "pool-a", ADMIN + "runtime-baseline", "cdi-v1",
                PRODUCT, A100, "nvidia.com/gpu.family", "ampere", "nvidia.com/gpu.sharing-strategy", "none")));
        NodeGpuDTO gpu = new NodeGpuDTO();
        node.setGpu(gpu);
        gpu.setProduct(A100);
        gpu.setNominalGb(40L);
        gpu.setSpecId("nvidia-a100-sxm4-40gb");
        gpu.setDiscovery("REPORTED");
        gpu.setMode("WHOLE");
        NodeGpuDTO.Resource resource = new NodeGpuDTO.Resource();
        resource.setProduct(A100);
        resource.setNominalGb(40L);
        resource.setAllocatable(2L);
        resource.setRemaining(1L);
        gpu.getResources().put(KEY, resource);
        gpu.getDriver().setVersion("595.91.07");
        return node;
    }

    private GpuOperatorPreflightDTO probe(List<NodeDTO> nodes) {
        GpuOperatorPreflightDTO p = new GpuOperatorPreflightDTO();
        p.setOperatorOwnership("PLATFORM");
        p.setKubernetesVersion("v1.37.4");
        p.getControllers().add(new GpuOperatorPreflightDTO.Controller("gpu-operator", "gpu-operator",
                "nvcr.io/nvidia/gpu-operator:v26.7.3", "v26.7.3", true, 1, 1, "PLATFORM"));
        for (NodeDTO n : nodes) {
            GpuOperatorPreflightDTO.NodeEvidence e = new GpuOperatorPreflightDTO.NodeEvidence();
            e.setName(n.getName());
            e.setProduct(n.getGpu().getProduct());
            e.setDriver(n.getGpu().getDriver());
            e.setToolkit(new NodeGpuDTO.Owner());
            e.getToolkit().setVersion("v1.20.2");
            e.setPluginVersion("v0.5.1");
            p.getNodes().add(e);
        }
        return p;
    }

    @Test void stableGroupChoosesFreeRepresentativesAndKeepsHardSpecLabels() {
        NodeDTO a = node("a");
        NodeDTO b = node("b");
        a.getGpu().getResources().get(KEY).setRemaining(0L);
        List<NodeDTO> nodes = List.of(b, a);
        GpuOperatorPreflightDTO p = probe(nodes);
        GpuValidationGroups.Group group = GpuValidationGroups.build("c1", nodes, p).getFirst();
        assertThat(group.scope()).isEqualTo("POOL");
        assertThat(group.nodes()).containsExactly("a", "b");
        assertThat(group.representative()).isEqualTo("b");
        assertThat(group.busyNodes()).containsExactly("a");
        assertThat(group.selector()).containsEntry(ADMIN + "pool", "pool-a");
        assertThat(group.officialStatus()).isEqualTo("SUPPORTED");
        String key = group.groupKey();
        assertThat(GpuValidationGroups.build("c2", nodes, p).getFirst().groupKey()).isNotEqualTo(key);
        a.getGpu().getResources().get(KEY).setRemaining(1L);
        assertThat(GpuValidationGroups.build("c1", List.of(a,b), p).getFirst().groupKey()).isEqualTo(key);
        assertThat(GpuValidationGroups.build("c1", nodes, p).getFirst().representative()).isEqualTo("a");
        assertThat(GpuValidationGroups.build("c1", nodes, p).getFirst().busyNodes()).isEmpty();
    }

    /** 本轮忙碌节点不进入历史配置和任务快照，缺少新盘点时不能沿用旧余量。 */
    @Test
    void busyNodesAreTransientAndExcludeIneligibleNodes() {
        NodeDTO busy = node("busy");
        NodeDTO unavailable = node("offline");
        NodeDTO unknown = node("unknown");
        busy.getGpu().getResources().get(KEY).setRemaining(0L);
        unavailable.getGpu().getResources().get(KEY).setRemaining(0L);
        unavailable.setStatus("False");
        unknown.getGpu().getResources().get(KEY).setRemaining(null);
        List<NodeDTO> nodes = List.of(busy, unavailable, unknown);
        GpuValidationGroups.Group group = GpuValidationGroups.build("c", nodes, probe(nodes)).getFirst();
        assertThat(group.busyNodes()).containsExactly("busy");
        JsonMapper json = JsonMapper.builder().build();
        String snapshot = json.writeValueAsString(group);
        assertThat(snapshot).doesNotContain("busyNodes");
        assertThat(json.readValue(snapshot, GpuValidationGroups.Group.class).busyNodes()).isEmpty();
        GpuValidationJobDTO request = new GpuValidationJobDTO();
        request.setTargetBusy(true);
        request.setExpectedPodUid("pod-uid");
        assertThat(json.writeValueAsString(request)).doesNotContain("targetBusy", "expectedPodUid");
    }

    @Test void scopesMissingConfigurationsAndSeparatesActualComponentChanges() {
        NodeDTO a = node("a");
        NodeDTO b = node("b");
        List<NodeDTO> nodes = List.of(a,b);
        GpuOperatorPreflightDTO p = probe(nodes);
        p.getNodes().getFirst().setPluginVersion("v0.5.0");
        assertThat(GpuValidationGroups.build("c", nodes, p)).hasSize(2);
        p.getNodes().getFirst().setPluginVersion("v0.5.1");
        a.getLabels().put("nvidia.com/gpu.family", "other");
        assertThat(GpuValidationGroups.build("c", nodes, p)).hasSize(2);
        a.getLabels().put("nvidia.com/gpu.family", "ampere");
        nodes.forEach(n -> n.getLabels().remove(ADMIN + "runtime-baseline"));
        assertThat(GpuValidationGroups.build("c", nodes, p)).hasSize(2).allMatch(g -> "NODE".equals(g.scope()));
    }

    @Test void conflictingToolkitAndDriverEvidenceCannotBeReusedAcrossNodes() {
        List<NodeDTO> nodes = List.of(node("a"), node("b"));
        GpuOperatorPreflightDTO p = probe(nodes);
        nodes.forEach(n -> {
            n.getLabels().put(ADMIN + "toolkit-owner", "host");
            n.getLabels().put(ADMIN + "toolkit-version", "v1.20.2");
        });
        p.getNodes().forEach(e -> e.getToolkit().setObserved("CONFLICT"));
        assertThat(GpuValidationGroups.build("c", nodes, p)).hasSize(2)
                .allMatch(g -> "NODE".equals(g.scope()) && !g.baseline().containsKey("toolkitVersion"));

        p.getNodes().forEach(e -> {
            e.getToolkit().setObserved("EXTERNAL");
            e.getToolkit().setVersion(null);
        });
        assertThat(GpuValidationGroups.build("c", nodes, p)).singleElement()
                .matches(g -> "POOL".equals(g.scope()) && "v1.20.2".equals(g.baseline().get("toolkitVersion")));

        p.getNodes().forEach(e -> {
            e.setDriver(new NodeGpuDTO.Owner());
            e.getDriver().setObserved("CONFLICT");
        });
        assertThat(GpuValidationGroups.build("c", nodes, p)).hasSize(2)
                .allMatch(g -> "NODE".equals(g.scope()) && !g.baseline().containsKey("driverVersion"));
    }

    @Test void busyAndBlockedGroupsRemainVisibleWithoutPassingOtherSpecifications() {
        NodeDTO a = node("a");
        List<NodeDTO> nodes = List.of(a);
        GpuOperatorPreflightDTO p = probe(nodes);
        NodeTaintDTO t = new NodeTaintDTO();
        t.setKey("maintenance");
        t.setEffect("NoSchedule");
        a.setTaints(List.of(t));
        GpuValidationGroups.Group blocked = GpuValidationGroups.build("c", nodes, p).getFirst();
        assertThat(blocked.officialStatus()).isEqualTo("SUPPORTED");
        assertThat(blocked.representative()).isNull();
        assertThat(blocked.blockedReason()).isNotBlank();
        t.setKey("nvidia.com/gpu");
        assertThat(GpuValidationGroups.build("c", nodes, p).getFirst().representative()).isEqualTo("a");
        a.getGpu().getResources().get(KEY).setRemaining(0L);
        GpuValidationGroups.Group busy = GpuValidationGroups.build("c", nodes, p).getFirst();
        assertThat(busy.representative()).isNull();
        assertThat(busy.blockedReason()).isNull();
        a.getGpu().setSpecId(null);
        a.getGpu().getResources().get(KEY).setProduct(null);
        GpuValidationGroups.Group mixed = GpuValidationGroups.build("c", nodes, p).getFirst();
        assertThat(mixed.scope()).isEqualTo("NODE");
        assertThat(mixed.blockedReason()).isNotBlank();
    }


    @Test void unlistedConsumerGpuCanStillBeSelectedForPlatformValidation() {
        NodeDTO n = node("rtx");
        n.getGpu().setProduct("NVIDIA-GeForce-RTX-4090");
        n.getGpu().setSpecId("nvidia-geforce-rtx-4090-24gb");
        n.getGpu().setNominalGb(24L);
        n.getLabels().put(PRODUCT,n.getGpu().getProduct());
        n.getLabels().put("nvidia.com/gpu.family","ada");
        NodeGpuDTO.Resource r = n.getGpu().getResources().remove(KEY);
        r.setProduct(n.getGpu().getProduct());
        r.setNominalGb(24L);
        n.getGpu().getResources().put("deviceclass.resource.kubernetes.io/"+n.getGpu().getSpecId(), r);
        List<NodeDTO> nodes = List.of(n);
        GpuValidationGroups.Group group = GpuValidationGroups.build("c", nodes, probe(nodes)).getFirst();
        assertThat(group.officialStatus()).isEqualTo("NOT_LISTED");
        assertThat(group.officialSource()).contains("/26.7/");
        assertThat(group.representative()).isEqualTo("rtx");
    }

    @Test void validationImageTracksThePlatformReleaseIncludingItsProject() {
        List<NodeDTO> nodes = List.of(node("gpu1"));
        GpuOperatorPreflightDTO preflight = probe(nodes);
        GpuOperatorPreflightDTO.Controller controller = preflight.getControllers().getFirst();
        GpuValidationGroups.Group upstream = GpuValidationGroups.build("c", nodes, preflight).getFirst();
        assertThat(upstream.baseline()).doesNotContainKey("cudaRepository");
        controller.setImage("harbor.example:8443/project/nvcr.io/nvidia/gpu-operator:v26.7.3");
        GpuValidationGroups.Group mirrored = GpuValidationGroups.build("c", nodes, preflight).getFirst();
        assertThat(mirrored.baseline()).containsEntry("cudaRepository","harbor.example:8443/project/docker.io/nvidia/cuda");
        assertThat(mirrored.groupKey()).isNotEqualTo(upstream.groupKey());
        controller.setImage("harbor.example/nvcr.io/nvidia/gpu-operator@sha256:1234");
        assertThat(GpuValidationGroups.cudaMirror(preflight)).isEqualTo("harbor.example/docker.io/nvidia/cuda");
        controller.setOwnership("EXTERNAL");
        assertThat(GpuValidationGroups.cudaMirror(preflight)).isNull();
    }
}
