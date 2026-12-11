package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.*;
import io.fabric8.kubernetes.api.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.coding.k8score.operations.core.GpuQuotaRulesTest.*;
import static org.assertj.core.api.Assertions.*;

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
        var n = node(name,"RTX-4090",KEY,1);
        var labels = new HashMap<>(n.getLabels());
        labels.put("zone",name);
        n.setLabels(labels);
        n.setStatus("True");
        return n;
    }

    private GpuSchedulingPreview inspect(Map<String,Map<String,Long>> used) {
        return GpuScheduling.preview("timestamp",nodes,used,rules,desired,"RTX-4090",KEY);
    }

    @Test void replicasFitIndividuallyAndUsageNeverPoolsDevicesAcrossNodes() {
        desired.getSpec().setNodeSelector(one.getGpu().getSelector());
        assertThat(inspect(Map.of()).candidates()).isEqualTo(2);
        desired.getSpec().getContainers().getFirst().getResources().setLimits(Map.of(KEY,new Quantity("2")));
        var result = inspect(Map.of());
        assertThat(result.perPod()).isEqualTo(2);
        assertThat(result.matched()).isEqualTo(2);
        assertThat(result.maxFree()).isOne();
        assertThat(inspect(null).maxFree()).isNull();
        assertThat(result.candidates()).isZero();
        assertThat(result.excluded()).containsEntry("单节点剩余卡数不足",2).containsEntry("未上报所选整卡规格",1);
        assertThat(inspect(null).excluded()).containsEntry("单节点余量未知",2);
    }

    @Test void selectorsAndOrTermsIntersectWithoutApplyingPreferences() {
        var affinity = new NodeAffinityBuilder()
                .withNewRequiredDuringSchedulingIgnoredDuringExecution()
                    .addNewNodeSelectorTerm().addNewMatchExpression().withKey("zone").withOperator("In").withValues("one").endMatchExpression()
                    .addNewMatchExpression().withKey("extra").withOperator("Exists").endMatchExpression().endNodeSelectorTerm()
                    .addNewNodeSelectorTerm().addNewMatchField().withKey("metadata.name").withOperator("In").withValues("two").endMatchField().endNodeSelectorTerm()
                .endRequiredDuringSchedulingIgnoredDuringExecution()
                .addNewPreferredDuringSchedulingIgnoredDuringExecution().withWeight(1).withNewPreference()
                    .addNewMatchExpression().withKey("role").withOperator("In").withValues("cpu")
                    .endMatchExpression().endPreference().endPreferredDuringSchedulingIgnoredDuringExecution().build();
        desired.getSpec().setNodeSelector(one.getGpu().getSelector());
        desired.getSpec().setAffinity(new AffinityBuilder().withNodeAffinity(affinity).build());
        var result = inspect(Map.of());
        assertThat(result.candidates()).isOne();
        assertThat(result.excluded()).containsEntry("不符合必需节点亲和性",1);
        assertThat(result.notes()).anyMatch(s -> s.contains("preferred"));
        desired.getSpec().setNodeSelector(Map.of("role","cpu"));
        assertThat(inspect(Map.of()).candidates()).isZero();
    }

    @Test void independentKeyDistinguishesConflictingSkuFromFutureUserPlacement() {
        String key = "devices.example/rtx";
        var node = node("n","RTX-4090",key,1);
        var nativeRules = GpuQuotaRules.from(List.of(node));
        var pod = pod(node,key);
        pod.getSpec().setNodeSelector(Map.of("team","future-pool"));
        assertThat(nativeRules.classify(pod)).containsEntry("RTX-4090",1L);
        pod.getSpec().setNodeSelector(Map.of(PRODUCT,"NVIDIA-A100"));
        assertThatThrownBy(() -> nativeRules.classify(pod)).hasMessageContaining("冲突");
    }

    @Test void hardTaintsReadinessCordonAndDirectBinding() {
        desired.getSpec().setNodeSelector(one.getGpu().getSelector());
        var taint = new NodeTaintDTO();
        taint.setKey("dedicated"); taint.setValue("gpu"); taint.setEffect("NoSchedule");
        one.setTaints(List.of(taint));
        two.setUnschedulable(true);
        assertThat(inspect(Map.of()).excluded()).containsEntry("存在未容忍的硬污点",1).containsEntry("节点已禁止调度",1);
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
        var active = new PodBuilder(desired).editMetadata().withDeletionTimestamp("now").endMetadata()
                .editSpec().withNodeName("one").endSpec().build();
        var finished = new PodBuilder(active).withNewStatus().withPhase("Succeeded").endStatus().build();
        var used = GpuScheduling.allocated(List.of(active,finished,desired));
        assertThat(used).containsExactlyEntriesOf(Map.of("one",Map.of(KEY,1L)));
        desired.getSpec().setNodeSelector(one.getGpu().getSelector());
        assertThat(inspect(used).candidates()).isOne();
    }
}
