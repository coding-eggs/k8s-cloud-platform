package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** 验证完整资源池切片与过期切片对 GPU 供给的影响。 */
class GpuQuotaRulesTest {
    static final String KEY = DraInventory.PREFIX + "rtx-4090";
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
        NodeGpuDTO.Resource resource = new NodeGpuDTO.Resource();
        resource.setProduct(product);
        resource.setNominalGb(24L);
        resource.setDriver("gpu.nvidia.com");
        resource.setCapacity(count);
        resource.setAllocatable(count);
        gpu.setResources(Map.of(key, resource));
        node.setGpu(gpu);
        return node;
    }
    static Pod pod(NodeDTO node, String key) {
        return new PodBuilder().withNewMetadata().withName("job").addToLabels(GpuQuotaRules.SPEC_LABEL, node.getGpu().getSpecId()).endMetadata()
                .withNewSpec().addNewContainer().withName("app")
                .withNewResources().addToLimits(key, new Quantity("1")).endResources().endContainer().endSpec().build();
    }
    @Test void usesCompleteSlicesAndIgnoresSharedDevices() {
        NodeDTO n = new NodeDTO();
        n.setName("wsl");
        Map<String, Object> device = Map.of("name","gpu-1","attributes",Map.of("type",Map.of("string","gpu"),"productName",Map.of("string","NVIDIA RTX 5090 D")),
                "capacity",Map.of("memory",Map.of("value","32607Mi")));
        GenericKubernetesResource slice = new GenericKubernetesResourceBuilder().withNewMetadata().withName("one").endMetadata()
                .addToAdditionalProperties("spec",Map.of("nodeName","wsl","driver",DraInventory.NVIDIA,
                        "pool",Map.of("name","one","generation",1,"resourceSliceCount",1),
                        "devices", List.of(device,Map.of("name","gpu-2","allowMultipleAllocations",true,
                            "attributes",device.get("attributes"),"capacity",device.get("capacity"))))).build();
        GenericKubernetesResource newer = new GenericKubernetesResourceBuilder().withNewMetadata().withName("next").endMetadata()
                .addToAdditionalProperties("spec",Map.of("nodeName","wsl","driver",DraInventory.NVIDIA,
                        "pool",Map.of("name","one","generation",2,"resourceSliceCount",2),
                        "devices",List.of(device))).build();
        GenericKubernetesResource foreign = new GenericKubernetesResourceBuilder(slice).addToAdditionalProperties("spec",
                Map.of("nodeName","wsl","driver","test.example.com",
                        "pool",Map.of("name","other","generation",1,"resourceSliceCount",1),
                        "devices",List.of(device))).build();
        DraInventory.merge(List.of(n),List.of(slice,newer,foreign));
        assertThat(GpuQuotaRules.from(List.of(n)).ids()).isEmpty();
        DraInventory.merge(List.of(n),List.of(slice));
        GpuQuotaRules rules = GpuQuotaRules.from(List.of(n));
        assertThat(rules.ids()).containsExactly("nvidia-rtx-5090-d-32gb");
        NodeGpuDTO.Resource resource=n.getGpu().getResources().values().iterator().next();
        assertThat(resource.getAllocatable()).isEqualTo(1L);
        assertThat(DraInventory.expression(resource)).contains("gpu.nvidia.com","31Gi","32Gi","NVIDIA RTX 5090 D");
    }

    @Test void sumsEligibleCardsBySpecWithoutSubtractingUsage() {
        NodeDTO a = node("a","rtx",KEY,2);
        NodeDTO b = node("b","rtx",KEY,1);
        NodeDTO paused = node("paused","rtx",KEY,4);
        NodeDTO offline = node("offline","rtx",KEY,5);
        NodeDTO unsupported = node("docker","rtx",KEY,6);
        NodeDTO other = node("other","a100",DraInventory.PREFIX+"a100",8);
        List<NodeDTO> nodes = List.of(a,b,paused,offline,unsupported,other);
        nodes.forEach(n -> n.setStatus("True"));
        a.getGpu().getResources().get(KEY).setRemaining(0L);
        paused.setUnschedulable(true);
        offline.setStatus("False");
        unsupported.setContainerRuntimeVersion("docker://29.0");
        GpuQuotaRules rules = GpuQuotaRules.from(nodes);
        assertThat(rules.allocatable("rtx-4090")).isEqualTo(3L);
        assertThat(rules.allocatable("a100")).isEqualTo(8L);
        assertThat(GpuQuotaRules.from(List.of(paused)).allocatable("rtx-4090")).isZero();
    }
}
