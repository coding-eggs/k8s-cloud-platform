package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class GpuQuotaRulesTest {
    static final String KEY = "nvidia.com/gpu";
    static final String PRODUCT = "nvidia.com/gpu.product";
    static NodeDTO node(String name, String product, String key, long count) {
        NodeDTO node = new NodeDTO();
        node.setName(name);
        node.setOs("linux");
        node.setContainerRuntimeVersion("containerd://2.0");
        node.setLabels(Map.of(PRODUCT, product, "nvidia.com/gpu.sharing-strategy", "none"));
        node.setExtendedResourceKeys(Set.of(key));
        NodeGpuDTO gpu = new NodeGpuDTO();
        gpu.setMode("WHOLE");
        gpu.setProduct(product);
        gpu.setSpecId(product);
        gpu.setNominalGb(24L);
        gpu.setSelector(node.getLabels());
        var resource = new NodeGpuDTO.Resource();
        resource.setCapacity(count);
        resource.setAllocatable(count);
        gpu.setResources(Map.of(key, resource));
        node.setGpu(gpu);
        return node;
    }
    static Pod pod(NodeDTO node, String key) {
        return new PodBuilder().withNewMetadata().withName("job").addToLabels(GpuQuotaRules.SPEC_LABEL, node.getGpu().getSpecId()).endMetadata()
                .withNewSpec().withNodeSelector(node.getLabels()).addNewContainer().withName("app")
                .withNewResources().addToLimits(key, new Quantity("1")).endResources().endContainer().endSpec().build();
    }

    @Test void keepsSpecIdentityAcrossPools() {
        var first = node("a","RTX-4090",KEY,1);
        var second = node("b","RTX-4090",KEY,1);
        var small = node("c","A100-40GB",KEY,1);
        small.getGpu().setNominalGb(40L);
        var large = node("d","A100-80GB",KEY,1);
        large.getGpu().setNominalGb(80L);
        for (var n : List.of(first,second,small,large)) {
            var labels = new HashMap<>(n.getLabels());
            labels.put("platform.node-restriction.kubernetes.io/gpu-pool",n.getName());
            n.setLabels(labels); n.getGpu().setSelector(labels);
        }
        var rules = GpuQuotaRules.from(List.of(first,second,small,large));
        assertThat(rules.classify(pod(first,KEY))).isEqualTo(rules.classify(pod(second,KEY)));
        var hardware = Map.of(PRODUCT, "RTX-4090", "nvidia.com/gpu.sharing-strategy", "none");
        assertThat(rules.selectors("RTX-4090")).containsExactly(hardware);
        var job = pod(first,KEY);
        job.getSpec().setNodeSelector(hardware);
        rules.checkBinding(job, "a", "system:kube-scheduler");
        rules.checkBinding(job, "b", "system:kube-scheduler");
        // Explicit placement remains a restriction even when the hardware is interchangeable.
        assertThatThrownBy(() -> rules.checkBinding(pod(first,KEY), "b", "system:kube-scheduler"))
                .hasMessageContaining("目标节点");
        assertThat(rules.classify(pod(small,KEY))).containsOnlyKeys("A100-40GB");
        assertThat(rules.classify(pod(large,KEY))).containsOnlyKeys("A100-80GB");
    }

    @Test void initPeaksIncludeSidecarsAndOverhead() {
        var node = node("n1", "4090", KEY, 1);
        var pod = pod(node, KEY);
        pod.getSpec().setInitContainers(List.of(
                new ContainerBuilder(pod.getSpec().getContainers().getFirst()).withRestartPolicy("Always").build(),
                new ContainerBuilder().withNewResources().addToLimits(KEY,new Quantity("3")).endResources().build()));
        pod.getSpec().setOverhead(Map.of(KEY,new Quantity("1")));
        assertThat(GpuQuotaRules.from(List.of(node)).classify(pod)).containsExactlyEntriesOf(Map.of("4090",5L));
    }

    @Test void conflictingSelectorsMixedHostsAndDirectBindingFailClosed() {
        var node = node("n1", "4090", KEY, 1);
        var rules = GpuQuotaRules.from(List.of(node));
        var pod = pod(node, KEY);
        pod.getSpec().setNodeName("n1");
        assertThatThrownBy(() -> rules.classify(pod)).isInstanceOf(IllegalArgumentException.class);
        pod.getSpec().setNodeName(null);
        assertThatThrownBy(() -> rules.checkBinding(pod,"n1","tenant")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rules.checkBinding(pod,"bad","system:kube-scheduler")).isInstanceOf(IllegalArgumentException.class);
        rules.checkBinding(pod,"n1","system:kube-scheduler");
        pod.getSpec().setNodeSelector(Map.of(PRODUCT,"A100"));
        assertThatThrownBy(() -> rules.classify(pod)).isInstanceOf(IllegalArgumentException.class);
        var mixed = node("n2","4090",KEY,2);
        assertThat(GpuQuotaRules.from(List.of(node,mixed)).resourceKeys()).isEmpty();
    }

    @Test void missingOrConflictingSkuAndMultipleResourceKeysCannotClaimBalances() {
        var a = node("n1","4090",KEY,1);
        var b = node("n2","A100","devices.example/a100",1);
        var rules = GpuQuotaRules.from(List.of(a,b));
        var p = pod(a,KEY);
        p.getMetadata().getLabels().clear();
        assertThatThrownBy(() -> rules.classify(p)).isInstanceOf(IllegalArgumentException.class);
        p.getMetadata().getLabels().put(GpuQuotaRules.SPEC_LABEL,"A100");
        assertThatThrownBy(() -> rules.classify(p)).isInstanceOf(IllegalArgumentException.class);
        p.getMetadata().getLabels().put(GpuQuotaRules.SPEC_LABEL,"4090");
        p.getSpec().getContainers().getFirst().getResources().getLimits().put("devices.example/a100",new Quantity("1"));
        assertThatThrownBy(() -> rules.classify(p)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void anUnmappedCustomKeyNeedsNonGpuAttestationOnEveryAdvertisingNode() {
        String key = "network.example/rdma";
        String label = "non-gpu.network.example.node-restriction.kubernetes.io/rdma";
        var a = node("n1","4090",KEY,1);
        var b = node("n2","A100",KEY,1);
        var p = pod(a,key);
        for (var n : List.of(a,b)) n.setExtendedResourceKeys(Set.of(KEY,key));
        a.setLabels(new HashMap<>(a.getLabels()));
        a.getLabels().put(label,"true");
        assertThatThrownBy(() -> GpuQuotaRules.from(List.of(a,b)).classify(p)).isInstanceOf(IllegalArgumentException.class);
        b.setLabels(new HashMap<>(b.getLabels()));
        b.getLabels().put(label,"true");
        assertThat(GpuQuotaRules.from(List.of(a,b)).classify(p)).isEmpty();
        a.getLabels().put("non-gpu.nvidia.com.node-restriction.kubernetes.io/gpu","true");
        assertThat(GpuQuotaRules.from(List.of(a)).classify(pod(a,KEY))).containsEntry("4090",1L);
    }

    @Test void podLevelResourcesDraAndEphemeralDeviceRequestsCannotSkipClassification() {
        var node = node("n1","4090",KEY,1);
        var rules = GpuQuotaRules.from(List.of(node));
        var p = pod(node,KEY);
        var resources = p.getSpec().getContainers().getFirst().getResources();
        p.getSpec().getContainers().getFirst().setResources(null);
        assertThat(rules.classify(p)).isEmpty();
        p.getSpec().setResources(resources);
        assertThatThrownBy(() -> rules.classify(p)).isInstanceOf(IllegalArgumentException.class);
        p.getSpec().setResources(null);
        p.getSpec().setResourceClaims(List.of(new PodResourceClaimBuilder().withName("device").build()));
        assertThatThrownBy(() -> rules.classify(p)).isInstanceOf(IllegalArgumentException.class);
        p.getSpec().setResourceClaims(List.of());
        p.getSpec().setEphemeralContainers(List.of(new EphemeralContainerBuilder().withResources(resources).build()));
        assertThatThrownBy(() -> rules.classify(p)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void conflictingProductMemoryAndAdministratorTierIsNotOffered() {
        var a = node("n1","NVIDIA-A100-40GB",KEY,1);
        a.getGpu().setNominalGb(80L);
        assertThat(GpuQuotaRules.from(List.of(a)).resourceKeys()).isEmpty();
    }

    @Test void nativeKeysAreUniqueAndUnapprovedKeysHaveZeroHardLimit() {
        var a = node("n1","4090","devices.example/rtx",1);
        var b = node("n2","A100","devices.example/a100",1);
        var rules = GpuQuotaRules.from(List.of(a,b));
        assertThat(rules.modes(false)).containsEntry("4090","NATIVE_KEY");
        assertThat(rules.hardLimits(Map.of("4090",2L))).containsEntry("requests.devices.example/rtx",2L)
                .containsEntry("requests.devices.example/a100",0L).containsEntry("requests.nvidia.com/gpu",0L);
        var pod = pod(a,"devices.example/rtx");
        pod.getMetadata().setLabels(Map.of());
        pod.getSpec().setNodeSelector(Map.of());
        assertThat(rules.classify(pod)).containsEntry("4090",1L);
        pod.getSpec().getContainers().getFirst().getResources().getLimits().put("devices.example/new",new Quantity("1"));
        assertThatThrownBy(() -> rules.classify(pod)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void poolAloneCannotProveWholeCardIsolation() {
        var whole = node("a","RTX-4090",KEY,1);
        var unknown = node("b","RTX-4090",KEY,1);
        for (var n : List.of(whole,unknown)) {
            var labels = new HashMap<>(n.getLabels());
            labels.put("platform.node-restriction.kubernetes.io/gpu-pool",n.getName());
            n.setLabels(labels);
            n.getGpu().setSelector(labels);
        }
        unknown.getGpu().setMode("UNKNOWN");
        assertThat(GpuQuotaRules.from(List.of(whole,unknown)).selectors("RTX-4090")).isEmpty();
    }
}
