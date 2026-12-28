package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.gpu.GpuCapacity;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddressBuilder;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeConditionBuilder;
import io.fabric8.kubernetes.api.model.NodeSpecBuilder;
import io.fabric8.kubernetes.api.model.NodeStatusBuilder;
import io.fabric8.kubernetes.api.model.NodeSystemInfoBuilder;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.TaintBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证节点地址、资源容量与状态的投影。 */
class CoreV1NodeConverterTest {

    private final CoreV1NodeConverter c = new CoreV1NodeConverter();

    @Test
    void revert_maps_identity_status_ips_and_capacity() {
        Node n = new NodeBuilder()
                .withMetadata(new ObjectMetaBuilder().withName("node1")
                        .withLabels(Map.of(
                                "node-role.kubernetes.io/control-plane", "",
                                "kubernetes.io/os", "linux")).build())
                .withSpec(new NodeSpecBuilder().withUnschedulable(true)
                        .withTaints(List.of(
                                new TaintBuilder().withKey("dedicated").withValue("gpu").withEffect("NoSchedule").build()))
                        .build())
                .withStatus(new NodeStatusBuilder()
                        .withNodeInfo(new NodeSystemInfoBuilder()
                                .withKubeletVersion("v1.29.0").withOsImage("Ubuntu 22.04")
                                .withArchitecture("amd64").withKernelVersion("5.15")
                                .withContainerRuntimeVersion("containerd://1.7").build())
                        .withAddresses(List.of(
                                new NodeAddressBuilder().withType("InternalIP").withAddress("192.168.85.162").build(),
                                new NodeAddressBuilder().withType("ExternalIP").withAddress("1.2.3.4").build()))
                        .addToCapacity("cpu", Quantity.parse("8"))
                        .addToCapacity("memory", Quantity.parse("16Gi"))
                        .addToAllocatable("cpu", Quantity.parse("7920m"))
                        .addToAllocatable("memory", Quantity.parse("15Gi"))
                        .addToAllocatable("pods", Quantity.parse("110"))
                        .withConditions(List.of(
                                new NodeConditionBuilder().withType("Ready").withStatus("True")
                                        .withReason("KubeletReady").withMessage("kubelet is ready").build()))
                        .build())
                .build();

        NodeDTO d = c.revert(n);
        assertThat(d.getName()).isEqualTo("node1");
        assertThat(d.getStatus()).isEqualTo("True"); // 透传 Ready 条件的 status 值（True=Ready）
        assertThat(d.getUnschedulable()).isTrue();
        assertThat(d.getRoles()).containsExactly("control-plane");
        assertThat(d.getKubeletVersion()).isEqualTo("v1.29.0");
        assertThat(d.getOs()).isEqualTo("linux");
        assertThat(d.getInternalIp()).isEqualTo("192.168.85.162");
        assertThat(d.getExternalIp()).isEqualTo("1.2.3.4");
        assertThat(d.getCpuCapacity()).isEqualByComparingTo("8");
        assertThat(d.getMemoryAllocatable()).isEqualByComparingTo("16106127360"); // 15Gi → 字节
        assertThat(d.getCpuAllocatable()).isEqualByComparingTo("7.92");            // 7920m → 核数
        assertThat(d.getPodsLimit()).isEqualTo(110L);
        assertThat(d.getConditions()).hasSize(1);
        assertThat(d.getTaints()).hasSize(1).first().extracting("key").isEqualTo("dedicated");
    }

    @Test
    void nodeHintsAndCapacityCannotCreateDraSupply() {
        Node n = new NodeBuilder().withNewMetadata().withName("g1")
                .addToLabels("nvidia.com/gpu.product", "NVIDIA-GeForce-RTX-4090")
                .addToLabels("nvidia.com/gpu.memory", "24564")
                .endMetadata().withNewStatus().addToAllocatable("nvidia.com/gpu", new Quantity("2"))
                .addToCapacity("nvidia.com/gpu", new Quantity("2")).endStatus().build();
        assertThat(c.revert(n).getGpu().getMode()).isEqualTo("UNKNOWN");
        assertThat(c.revert(n).getGpu().getSpecId()).isNull();
        n.getMetadata().getLabels().clear();
        n.getStatus().getCapacity().clear();
        n.getStatus().getAllocatable().clear();
        n.getMetadata().getLabels().put("platform.node-restriction.kubernetes.io/gpu-toolkit-owner", "host");
        assertThat(c.revert(n).getGpu().getDiscovery()).isEqualTo("PENDING");
        assertThat(c.revert(n).getGpu().getToolkit().getObserved()).isEqualTo("EXTERNAL");
        n.getMetadata().getLabels().put("nvidia.com/gpu.present", "false");
        assertThat(c.revert(n).getGpu()).isNull();
    }

    @Test
    void partialMigOrUnknownSharingEvidenceDoesNotPublishWholeCards() {
        Node n = new NodeBuilder().withNewMetadata().withName("a")
                .addToLabels("nvidia.com/gpu.product", "NVIDIA-A100-SXM4-80GB")
                .addToLabels("nvidia.com/gpu.sharing-strategy", "none")
                .addToLabels("nvidia.com/mig.strategy", "single")
                .endMetadata().withNewStatus().addToAllocatable("nvidia.com/gpu", new Quantity("7")).endStatus().build();
        assertThat(c.revert(n).getGpu().getSpecId()).isNull();
        n.getMetadata().getLabels().remove("nvidia.com/mig.strategy");
        n.getMetadata().getLabels().put("nvidia.com/gpu.sharing-strategy", "unrecognized");
        n.getMetadata().getLabels().put("platform.node-restriction.kubernetes.io/gpu-mode", "whole");
        assertThat(c.revert(n).getGpu().getSpecId()).isNull();
    }

    /** 老节点可能只有单个网段，双栈节点优先采用有内容的多值字段，不能拼出空项或 null 字样。 */
    @Test
    void podCidrsPreferOrderedNonblankEntriesAndFallBackToSingular() {
        Node node = new NodeBuilder().withNewSpec().withPodCIDR("10.1.0.0/24").endSpec().build();
        assertThat(c.revert(node).getPodCidr()).isEqualTo("10.1.0.0/24");

        node.getSpec().setPodCIDRs(Arrays.asList("fd00::/64", null, " ", "10.2.0.0/24"));
        assertThat(c.revert(node).getPodCidr()).isEqualTo("fd00::/64,10.2.0.0/24");
        node.getSpec().setPodCIDRs(Arrays.asList(null, ""));
        assertThat(c.revert(node).getPodCidr()).isEqualTo("10.1.0.0/24");
        node.getSpec().setPodCIDRs(null);
        assertThat(c.revert(node).getPodCidr()).isEqualTo("10.1.0.0/24");
        node.getSpec().setPodCIDR(" ");
        assertThat(c.revert(node).getPodCidr()).isNull();
    }

    /** 上限按完整 Quantity 换算，只有非负整数能表示 Pod 个数。 */
    @ParameterizedTest
    @CsvSource({"110.0,110", "110000m,110", "1k,1000", "1e3,1000", "1Ki,1024", "0,0",
            "9223372036854775807,9223372036854775807"})
    void podLimitUsesTheWholeQuantity(String quantity, long expected) {
        Node node = new NodeBuilder().withNewStatus().addToAllocatable("pods", Quantity.parse(quantity))
                .endStatus().build();
        assertThat(c.revert(node).getPodsLimit()).isEqualTo(expected);
    }

    /** 单个异常上限不能中断列表转换，也不能把未知上限显示成 0 或改变 GPU 供给。 */
    @ParameterizedTest
    @ValueSource(strings = {"0.5", "999m", "-1", "9223372036854775808", "bad"})
    void invalidPodLimitDoesNotHideOtherResources(String quantity) {
        Node node = new NodeBuilder().withNewMetadata().withName("gpu-node")
                .addToLabels("nvidia.com/gpu.present", "true").endMetadata()
                .withNewStatus().addToCapacity("nvidia.com/gpu", Quantity.parse("2"))
                .addToAllocatable("a.example/other", Quantity.parse("1"))
                .addToAllocatable("nvidia.com/gpu", Quantity.parse("1"))
                .addToAllocatable("cpu", Quantity.parse("250m")).endStatus().build();
        node.getStatus().getAllocatable().put("pods",
                "bad".equals(quantity) ? new Quantity(quantity, "") : Quantity.parse(quantity));

        NodeDTO result = c.revert(node);
        assertThat(result.getPodsLimit()).isNull();
        assertThat(result.getCpuAllocatable()).isEqualByComparingTo("0.25");
        assertThat(result.getExtendedResourceKeys()).containsExactly("a.example/other", "nvidia.com/gpu");
        assertThat(result.getGpu().getMode()).isEqualTo("UNKNOWN");
        assertThat(result.getGpu().getSpecId()).isNull();
    }

    /** 缺标签的节点保留 GPU 待发现状态，未知的 Ready、调度开关和资源上限保持缺失。 */
    @Test
    void nullLabelsDoNotRequireGpuOrReadinessEvidence() {
        Node node = new NodeBuilder().withNewMetadata().withName("joining").endMetadata()
                .withNewStatus().endStatus().build();
        node.getMetadata().setLabels(null);
        NodeDTO result = c.revert(node);
        assertThat(result.getLabels()).isEmpty();
        assertThat(result.getRoles()).isEmpty();
        assertThat(result.getGpu().getDiscovery()).isEqualTo("PENDING");
        assertThat(result.getStatus()).isNull();
        assertThat(result.getUnschedulable()).isNull();
        assertThat(result.getPodsLimit()).isNull();
    }

    /** 过滤空项仍保留原顺序、污点作用和最后一条 Ready 的原始状态。 */
    @Test
    void skipsNullRowsAndRetainsReadyAndTaintSemantics() {
        Node node = new NodeBuilder().withNewSpec().withUnschedulable(true).endSpec()
                .withNewStatus().endStatus().build();
        node.getSpec().setTaints(Arrays.asList(null,
                new TaintBuilder().withKey("dedicated").withEffect("NoExecute").build()));
        node.getStatus().setAddresses(Arrays.asList(null,
                new NodeAddressBuilder().withType("ExternalIP").withAddress("2001:db8::5").build()));
        node.getStatus().setConditions(Arrays.asList(
                new NodeConditionBuilder().withType("Ready").withStatus("True").build(), null,
                new NodeConditionBuilder().withType("Ready").withStatus("Unknown").withReason("stale")
                        .withMessage("waiting").withLastHeartbeatTime("hb").withLastTransitionTime("ts").build(),
                new NodeConditionBuilder().withType("DiskPressure").withStatus("False").build()));

        NodeDTO result = c.revert(node);
        assertThat(result.getUnschedulable()).isTrue();
        assertThat(result.getTaints()).singleElement().extracting("key", "effect")
                .containsExactly("dedicated", "NoExecute");
        assertThat(result.getExternalIp()).isEqualTo("2001:db8::5");
        assertThat(result.getStatus()).isEqualTo("Unknown");
        assertThat(result.getConditions()).extracting("type").containsExactly("Ready", "Ready", "DiskPressure");
        assertThat(result.getConditions()).extracting("reason").containsExactly(null, "stale", null);
        assertThat(result.getConditions()).extracting("lastHeartbeatTime").containsExactly(null, "hb", null);
        assertThat(result.getConditions()).extracting("lastTransitionTime").containsExactly(null, "ts", null);
    }

    /** 非空标签仍然优先于 nodeInfo，只有空标签才回退到节点报告的系统。 */
    @Test
    void osUsesReportedSystemOnlyWhenLabelIsMissingOrBlank() {
        Node node = new NodeBuilder().withNewMetadata().addToLabels("kubernetes.io/os", " ")
                .endMetadata().withNewStatus().withNewNodeInfo().withOperatingSystem("linux")
                .endNodeInfo().endStatus().build();
        assertThat(c.revert(node).getOs()).isEqualTo("linux");
        node.getMetadata().getLabels().put("kubernetes.io/os", "windows");
        assertThat(c.revert(node).getOs()).isEqualTo("windows");
        node.getMetadata().getLabels().clear();
        assertThat(c.revert(node).getOs()).isEqualTo("linux");
    }

    /** 资源提示只用于发现，运行环境、Ready 和封锁开关仍由共享供给条件逐项判定。 */
    @ParameterizedTest
    @CsvSource({"linux,containerd://2,True,false,true", "linux,cri-o://1,True,false,true",
            "linux,containerd://2,Unknown,false,false", "linux,crio://1,False,false,false",
            "linux,containerd://2,True,true,false", "windows,containerd://2,True,false,false",
            "linux,docker://1,True,false,false"})
    void gpuEligibilityStillUsesRuntimeReadyAndCordon(String os, String runtime, String ready,
                                                       boolean cordoned, boolean eligible) {
        Node node = new NodeBuilder().withNewMetadata().addToLabels("kubernetes.io/os", os)
                .addToLabels("nvidia.com/gpu.present", "true").endMetadata()
                .withNewSpec().withUnschedulable(cordoned).endSpec()
                .withNewStatus().withNewNodeInfo().withContainerRuntimeVersion(runtime).endNodeInfo()
                .addNewCondition().withType("Ready").withStatus(ready).endCondition()
                .addToAllocatable("nvidia.com/gpu", Quantity.parse("4")).endStatus().build();

        NodeDTO result = c.revert(node);
        assertThat(GpuCapacity.contributes(result)).isEqualTo(eligible);
        assertThat(result.getGpu().getSpecId()).isNull();
        assertThat(result.getGpu().getMode()).isEqualTo("UNKNOWN");
    }

    @Test
    void revert_null_returns_null() {
        assertThat(c.revert(null)).isNull();
    }
}
