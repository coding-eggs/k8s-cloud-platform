package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeList;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Taint;
import io.fabric8.kubernetes.api.model.TaintBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/** 用 Fabric8 的 edit 回调验证字段省略、显式清空和保留现有污点时间的行为。 */
@ExtendWith(MockitoExtension.class)
class NodeLabelTaintUpdateTest {

    private static final String ADDED = "2026-01-05T08:15:00Z";
    private static final String NAME = "worker";
    @Mock
    private KubernetesClient client;
    @Mock
    private NonNamespaceOperation<Node, NodeList, Resource<Node>> nodes;
    @Mock
    private Resource<Node> resource;
    private CoreV1NodeOperations ops;
    private final Node live = new NodeBuilder().withNewMetadata().withName(NAME)
            .addToLabels("team", "blue").endMetadata()
            .withNewSpec().withUnschedulable(true).withTaints(
                    new TaintBuilder().withKey("pool").withEffect("NoExecute")
                            .withValue("a").withTimeAdded(ADDED).build(),
                    new TaintBuilder().withKey("drain").withEffect("NoExecute").withTimeAdded(ADDED).build())
            .endSpec().build();

    @BeforeEach
    void setUp() {
        ops = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
        when(client.nodes()).thenReturn(nodes);
        when(nodes.withName(NAME)).thenReturn(resource);
        when(resource.edit(ArgumentMatchers.<UnaryOperator<Node>>any())).thenAnswer(call -> {
            UnaryOperator<Node> change = call.getArgument(0);
            return change.apply(live);
        });
    }

    /** 只提交标签不触碰污点，显式空映射只清除标签。 */
    @Test
    void labelsOnlyPreserveLiveTaints() {
        NodeDTO saved = ops.updateLabelsTaints(NAME, Map.of("owner", "new"), null);
        assertThat(saved.getLabels()).containsExactlyEntriesOf(Map.of("owner", "new"));
        assertThat(saved.getTaints()).hasSize(2);
        assertThat(live.getSpec().getTaints()).extracting(Taint::getTimeAdded).containsExactly(ADDED, ADDED);
        ops.updateLabelsTaints(NAME, Map.of(), null);
        assertThat(live.getMetadata().getLabels()).isEmpty();
        assertThat(live.getSpec().getTaints()).hasSize(2);
    }

    /** 显式空列表清除污点，未提交的标签和其他调度字段不变。 */
    @Test
    void emptyTaintsOnlyClearTaints() {
        NodeDTO saved = ops.updateLabelsTaints(NAME, null, List.of());
        assertThat(saved.getTaints()).isEmpty();
        assertThat(saved.getLabels()).containsExactlyEntriesOf(Map.of("team", "blue"));
        assertThat(saved.getUnschedulable()).isTrue();
    }

    /** 未提交两个字段时，不能创建原本缺失的 spec 或清空已有标签。 */
    @Test
    void nullFieldsLeaveAbsentSpecAlone() {
        live.setSpec(null);
        ops.updateLabelsTaints(NAME, null, null);
        assertThat(live.getMetadata().getLabels()).containsEntry("team", "blue");
        assertThat(live.getSpec()).isNull();
    }

    /** 表单会把无值污点回传为空串，重排和修改标签都不应重置 NoExecute 计时。 */
    @Test
    void keepsUnchangedTaintTimesInSubmittedOrder() {
        ops.updateLabelsTaints(NAME, Map.of("team", "green"), List.of(
                taint("drain", "", "NoExecute"), taint("pool", "a", "NoExecute")));
        List<Taint> actual = live.getSpec().getTaints();
        assertThat(actual).extracting(Taint::getKey).containsExactly("drain", "pool");
        assertThat(actual).extracting(Taint::getTimeAdded).containsExactly(ADDED, ADDED);
        assertThat(live.getMetadata().getLabels()).containsEntry("team", "green");
    }

    /** 新增或更改 key、value、effect 的条目不得继承原污点时间，删除的条目不得回填。 */
    @Test
    void changedTaintsNeverInheritStaleTime() {
        ops.updateLabelsTaints(NAME, Map.of(), List.of(taint("pool", "b", "NoExecute"),
                taint("pool", "a", "NoSchedule"), taint("new", "a", "NoExecute")));
        List<Taint> actual = live.getSpec().getTaints();
        assertThat(actual).extracting(Taint::getKey).containsExactly("pool", "pool", "new");
        assertThat(actual).extracting(Taint::getTimeAdded).containsOnlyNulls();
        assertThat(live.getMetadata().getLabels()).isEmpty();
    }

    /** 编辑已经完成后，异常 Pod 上限不能让接口误报写入失败。 */
    @Test
    void invalidLimitDoesNotFailTheEditResponse() {
        live.setStatus(new NodeBuilder().withNewStatus().addToAllocatable("pods", Quantity.parse("2.5"))
                .endStatus().build().getStatus());
        NodeDTO saved = ops.updateLabelsTaints(NAME, Map.of("team", "new"), List.of());
        assertThat(saved.getPodsLimit()).isNull();
        assertThat(saved.getLabels()).containsEntry("team", "new");
    }

    private NodeTaintDTO taint(String key, String value, String effect) {
        NodeTaintDTO result = new NodeTaintDTO();
        result.setKey(key);
        result.setValue(value);
        result.setEffect(effect);
        return result;
    }
}
