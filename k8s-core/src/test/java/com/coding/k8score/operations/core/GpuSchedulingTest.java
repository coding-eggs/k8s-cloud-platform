package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.*;
import io.fabric8.kubernetes.api.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.coding.k8score.operations.core.GpuQuotaRulesTest.*;
import static org.assertj.core.api.Assertions.*;

/** 验证单个副本与多个副本的设备放置条件。 */
class GpuSchedulingTest {
    private final NodeDTO one = ready("one");
    private final NodeDTO two = ready("two");
    private final NodeDTO cpu = new NodeDTO();
    private final List<NodeDTO> nodes = List.of(one,two,cpu);
    private final GpuQuotaRules rules = GpuQuotaRules.from(nodes);
    private final Pod desired = pod(one,KEY);
    GpuSchedulingTest() {
        cpu.setName("cpu");
        cpu.setStatus("True");
        cpu.setLabels(Map.of("role","cpu"));
    }
    private static NodeDTO ready(String name) {
        NodeDTO n = node(name,"rtx-4090",KEY,1);
        HashMap<String, String> labels = new HashMap<>(n.getLabels());
        labels.put("zone",name);
        n.setLabels(labels);
        n.setStatus("True");
        return n;
    }

    private GpuSchedulingPreview inspect(Map<String,Map<String,Long>> used) {
        return GpuScheduling.preview("timestamp",nodes,used,rules,desired,"rtx-4090",KEY);
    }

    @Test void replicasFitIndividuallyAndUsageNeverPoolsDevicesAcrossNodes() {
        assertThat(inspect(Map.of()).candidates()).isEqualTo(2);
        desired.getSpec().getContainers().getFirst().getResources().setLimits(Map.of(KEY,new Quantity("2")));
        GpuSchedulingPreview result = inspect(Map.of());
        assertThat(result.perPod()).isEqualTo(2);
        assertThat(result.matched()).isEqualTo(2);
        assertThat(result.maxFree()).isOne();
        assertThat(inspect(null).maxFree()).isNull();
        assertThat(result.candidates()).isZero();
        assertThat(result.excluded()).containsEntry("单台节点的空闲 GPU 不够运行一个 Pod",2).containsEntry("节点未上报所选 GPU 规格",1);
        assertThat(inspect(null).excluded()).containsEntry("无法确认节点还有多少空闲 GPU",2);
    }

    @Test void selectorsAndOrTermsIntersectWithoutApplyingPreferences() {
        NodeAffinity affinity = new NodeAffinityBuilder()
                .withNewRequiredDuringSchedulingIgnoredDuringExecution()
                    .addNewNodeSelectorTerm().addNewMatchExpression().withKey("zone").withOperator("In").withValues("one").endMatchExpression()
                    .addNewMatchExpression().withKey("extra").withOperator("Exists").endMatchExpression().endNodeSelectorTerm()
                    .addNewNodeSelectorTerm().addNewMatchField().withKey("metadata.name").withOperator("In").withValues("two").endMatchField().endNodeSelectorTerm()
                .endRequiredDuringSchedulingIgnoredDuringExecution()
                .addNewPreferredDuringSchedulingIgnoredDuringExecution().withWeight(1).withNewPreference()
                    .addNewMatchExpression().withKey("role").withOperator("In").withValues("cpu")
                    .endMatchExpression().endPreference().endPreferredDuringSchedulingIgnoredDuringExecution().build();
        desired.getSpec().setAffinity(new AffinityBuilder().withNodeAffinity(affinity).build());
        GpuSchedulingPreview result = inspect(Map.of());
        assertThat(result.candidates()).isOne();
        assertThat(result.excluded()).containsEntry("不满足节点亲和性的必选条件",1);
        assertThat(result.notes()).anyMatch(s -> s.contains("preferred"));
        desired.getSpec().setNodeSelector(Map.of("role","cpu"));
        assertThat(inspect(Map.of()).candidates()).isZero();
    }

    @Test void hardTaintsReadinessCordonAndDirectBinding() {
        NodeTaintDTO taint = new NodeTaintDTO();
        taint.setKey("dedicated"); taint.setValue("gpu"); taint.setEffect("NoSchedule");
        one.setTaints(List.of(taint));
        two.setUnschedulable(true);
        assertThat(inspect(Map.of()).excluded()).containsEntry("Pod 不能容忍节点上的污点",1).containsEntry("节点已禁止调度",1);
        desired.getSpec().setTolerations(List.of(new TolerationBuilder().withOperator("Exists").withEffect("NoSchedule").build()));
        assertThat(inspect(Map.of()).candidates()).isOne();
        one.setStatus("False");
        assertThat(inspect(Map.of()).excluded()).containsEntry("节点未就绪",1);
        desired.getSpec().setNodeName("cpu");
        assertThat(inspect(Map.of()).directBindingError()).contains("没有 GPU");
        desired.getSpec().setNodeName("missing");
        assertThat(inspect(Map.of()).directBindingError()).contains("无法核验");
        desired.getSpec().setNodeName("two");
        assertThat(inspect(Map.of()).directBindingError()).contains("调度器");
    }

    @Test void usageIncludesTerminatingBoundPodsAndIgnoresFinishedAndUnscheduledPods() {
        Pod active = new PodBuilder(desired).editMetadata().withDeletionTimestamp("now").endMetadata()
                .editSpec().withNodeName("one").endSpec().build();
        Pod finished = new PodBuilder(active).withNewStatus().withPhase("Succeeded").endStatus().build();
        Map<String, Map<String, Long>> used = GpuScheduling.allocated(List.of(active,finished,desired));
        assertThat(used).containsExactlyEntriesOf(Map.of("one",Map.of(KEY,1L)));
        assertThat(inspect(used).candidates()).isOne();
    }

    /** 同时不满足多个条件时只统计最先触发的原因。 */
    @Test
    void explicitBindingTakesPriorityOverReadinessAndCordon() {
        desired.getSpec().setNodeName("one");
        one.setStatus("False");
        one.setUnschedulable(true);
        two.setStatus("False");
        GpuSchedulingPreview result = inspect(Map.of());
        assertThat(result.matched()).isZero();
        assertThat(result.candidates()).isZero();
        assertThat(result.excluded()).isEqualTo(Map.of("非指定节点", 2, "节点未就绪", 1));
    }
}
