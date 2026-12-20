package com.coding.common.models.k8s.gpu;

import com.coding.common.models.k8s.dto.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

class GpuValidationGroupsTest {
    private static final String ADMIN = "platform.node-restriction.kubernetes.io/gpu-";
    private static final String PRODUCT = "nvidia.com/gpu.product";
    private static final String KEY = "deviceclass.resource.kubernetes.io/nvidia-a100-sxm4-40gb";
    private static final String A100 = "NVIDIA-A100-SXM4-40GB";

    private NodeDTO node(String name) {
        var node = new NodeDTO();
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
        var gpu = new NodeGpuDTO();
        node.setGpu(gpu);
        gpu.setProduct(A100);
        gpu.setNominalGb(40L);
        gpu.setSpecId("nvidia-a100-sxm4-40gb");
        gpu.setDiscovery("REPORTED");
        gpu.setMode("WHOLE");
        var resource = new NodeGpuDTO.Resource();
        resource.setProduct(A100);
        resource.setNominalGb(40L);
        resource.setAllocatable(2L);
        resource.setRemaining(1L);
        gpu.getResources().put(KEY, resource);
        gpu.getDriver().setVersion("595.91.07");
        return node;
    }

    private GpuOperatorPreflightDTO probe(List<NodeDTO> nodes) {
        var p = new GpuOperatorPreflightDTO();
        p.setOperatorOwnership("PLATFORM");
        p.setKubernetesVersion("v1.37.4");
        p.getControllers().add(new GpuOperatorPreflightDTO.Controller("gpu-operator", "gpu-operator",
                "nvcr.io/nvidia/gpu-operator:v26.7.3", "v26.7.3", true, 1, 1, "PLATFORM"));
        for (var n : nodes) {
            var e = new GpuOperatorPreflightDTO.NodeEvidence();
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
        var a = node("a");
        var b = node("b");
        a.getGpu().getResources().get(KEY).setRemaining(0L);
        var nodes = List.of(b, a);
        var p = probe(nodes);
        var group = GpuValidationGroups.build("c1", nodes, p).getFirst();
        assertThat(group.scope()).isEqualTo("POOL");
        assertThat(group.nodes()).containsExactly("a", "b");
        assertThat(group.representative()).isEqualTo("b");
        assertThat(group.selector()).containsEntry(ADMIN + "pool", "pool-a");
        assertThat(group.officialStatus()).isEqualTo("SUPPORTED");
        var key = group.groupKey();
        assertThat(GpuValidationGroups.build("c2", nodes, p).getFirst().groupKey()).isNotEqualTo(key);
        a.getGpu().getResources().get(KEY).setRemaining(1L);
        assertThat(GpuValidationGroups.build("c1", List.of(a,b), p).getFirst().groupKey()).isEqualTo(key);
        assertThat(GpuValidationGroups.build("c1", nodes, p).getFirst().representative()).isEqualTo("a");
    }

    @Test void scopesMissingConfigurationsAndSeparatesActualComponentChanges() {
        var a = node("a");
        var b = node("b");
        var nodes = List.of(a,b);
        var p = probe(nodes);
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
        var nodes = List.of(node("a"), node("b"));
        var p = probe(nodes);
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
        var a = node("a");
        var nodes = List.of(a);
        var p = probe(nodes);
        var t = new NodeTaintDTO();
        t.setKey("maintenance");
        t.setEffect("NoSchedule");
        a.setTaints(List.of(t));
        var blocked = GpuValidationGroups.build("c", nodes, p).getFirst();
        assertThat(blocked.officialStatus()).isEqualTo("SUPPORTED");
        assertThat(blocked.representative()).isNull();
        assertThat(blocked.blockedReason()).isNotBlank();
        t.setKey("nvidia.com/gpu");
        assertThat(GpuValidationGroups.build("c", nodes, p).getFirst().representative()).isEqualTo("a");
        a.getGpu().getResources().get(KEY).setRemaining(0L);
        var busy = GpuValidationGroups.build("c", nodes, p).getFirst();
        assertThat(busy.representative()).isNull();
        assertThat(busy.blockedReason()).isNull();
        a.getGpu().setSpecId(null);
        a.getGpu().getResources().get(KEY).setProduct(null);
        var mixed = GpuValidationGroups.build("c", nodes, p).getFirst();
        assertThat(mixed.scope()).isEqualTo("NODE");
        assertThat(mixed.blockedReason()).isNotBlank();
    }


    @Test void unlistedConsumerGpuCanStillBeSelectedForPlatformValidation() {
        var n = node("rtx");
        n.getGpu().setProduct("NVIDIA-GeForce-RTX-4090");
        n.getGpu().setSpecId("nvidia-geforce-rtx-4090-24gb");
        n.getGpu().setNominalGb(24L);
        n.getLabels().put(PRODUCT,n.getGpu().getProduct());
        n.getLabels().put("nvidia.com/gpu.family","ada");
        var r = n.getGpu().getResources().remove(KEY);
        r.setProduct(n.getGpu().getProduct());
        r.setNominalGb(24L);
        n.getGpu().getResources().put("deviceclass.resource.kubernetes.io/"+n.getGpu().getSpecId(), r);
        var nodes = List.of(n);
        var group = GpuValidationGroups.build("c", nodes, probe(nodes)).getFirst();
        assertThat(group.officialStatus()).isEqualTo("NOT_LISTED");
        assertThat(group.officialSource()).contains("/26.7/");
        assertThat(group.representative()).isEqualTo("rtx");
    }

    @Test void validationImageTracksThePlatformReleaseIncludingItsProject() {
        var nodes = List.of(node("gpu1"));
        var preflight = probe(nodes);
        var controller = preflight.getControllers().getFirst();
        var upstream = GpuValidationGroups.build("c", nodes, preflight).getFirst();
        assertThat(upstream.baseline()).doesNotContainKey("cudaRepository");
        controller.setImage("harbor.example:8443/project/nvcr.io/nvidia/gpu-operator:v26.7.3");
        var mirrored = GpuValidationGroups.build("c", nodes, preflight).getFirst();
        assertThat(mirrored.baseline()).containsEntry("cudaRepository","harbor.example:8443/project/docker.io/nvidia/cuda");
        assertThat(mirrored.groupKey()).isNotEqualTo(upstream.groupKey());
        controller.setImage("harbor.example/nvcr.io/nvidia/gpu-operator@sha256:1234");
        assertThat(GpuValidationGroups.cudaMirror(preflight)).isEqualTo("harbor.example/docker.io/nvidia/cuda");
        controller.setOwnership("EXTERNAL");
        assertThat(GpuValidationGroups.cudaMirror(preflight)).isNull();
    }
}
