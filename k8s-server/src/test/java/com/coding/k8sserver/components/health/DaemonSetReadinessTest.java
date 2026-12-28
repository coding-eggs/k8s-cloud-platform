package com.coding.k8sserver.components.health;

import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.ControllerRevision;
import io.fabric8.kubernetes.api.model.apps.ControllerRevisionBuilder;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.DaemonSetBuilder;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.coding.k8sserver.components.health.DaemonSetReadiness.check;
import static com.coding.k8sserver.components.health.DaemonSetReadiness.offlineNodes;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证 DaemonSet 就绪状态与补充查询的触发条件。 */
class DaemonSetReadinessTest {
    private static final Map<String, String> BEFORE = Map.of("gpu", "gpu-uid");
    private static final Supplier<List<ControllerRevision>> REVISIONS = () -> List.of(revision("ds", 5, "new"));

    private static DaemonSet daemonSet(int desired, int available) {
        return new DaemonSetBuilder().withNewMetadata().withName("exporter").withUid("ds").withGeneration(3L)
                .endMetadata().withNewStatus().withObservedGeneration(3L)
                .withCurrentNumberScheduled(desired).withDesiredNumberScheduled(desired)
                .withUpdatedNumberScheduled(desired).withNumberMisscheduled(0)
                .withNumberReady(available).withNumberAvailable(available).withNumberUnavailable(desired - available)
                .endStatus().build();
    }

    private static Node node(String name, String ready) {
        return new NodeBuilder().withNewMetadata().withName(name).withUid(name + "-uid").endMetadata()
                .withNewStatus().addNewCondition().withType("Ready").withStatus(ready)
                .withReason("Unknown".equals(ready) ? "NodeStatusUnknown" : "KubeletReady")
                .endCondition().endStatus().build();
    }

    private static Pod pod(String node, boolean ready) {
        return pod(node, ready, "new");
    }

    private static Pod pod(String node, boolean ready, String hash) {
        return new PodBuilder().withNewMetadata().withName("exporter-" + node)
                .addToLabels("controller-revision-hash", hash)
                .addNewOwnerReference().withUid("ds").withController(true).endOwnerReference().endMetadata()
                .withNewSpec().withNodeName(node).endSpec().withNewStatus().withPhase("Running")
                .addNewCondition().withType("Ready").withStatus(ready ? "True" : "False").endCondition()
                .addNewCondition().withType("ContainersReady").withStatus("True").endCondition()
                .endStatus().build();
    }

    private static ControllerRevision revision(String uid, long number, String hash) {
        return new ControllerRevisionBuilder().withRevision(number).withNewMetadata()
                .addNewOwnerReference().withUid(uid).withController(true).endOwnerReference()
                .addToLabels("controller-revision-hash", hash).endMetadata().build();
    }

    @Test
    void noExtraQueriesForHealthyOrZeroDesiredDaemonSets() {
        for (int desired : List.of(0, 4)) {
            assertThat(check(daemonSet(desired, desired), BEFORE, null, null, null))
                    .isEqualTo(new DaemonSetReadiness.Result(null, List.of()));
        }
    }

    /** 节点选择范围缩小至零时，仍要等不再符合条件的节点清除旧 Pod。 */
    @Test
    void zeroDesiredWaitsForMisscheduledPodsToDisappear() {
        DaemonSet ds = daemonSet(0, 0);
        ds.getStatus().setNumberMisscheduled(1);
        assertThat(check(ds, BEFORE, null, null, null).waiting()).contains("调度");
        ds.getStatus().setNumberMisscheduled(0);
        assertThat(check(ds, BEFORE, null, null, null)).isEqualTo(new DaemonSetReadiness.Result(null, List.of()));
    }

    /** 同一组旧副本在手动删除策略下已可用，滚动更新则必须继续等新版本。 */
    @Test
    void onDeleteAcceptsAvailableOldPodsWithoutWaitingForAutomaticReplacement() {
        DaemonSet ds = new DaemonSetBuilder(daemonSet(2, 2)).withNewSpec()
                .withNewUpdateStrategy().withType("OnDelete").endUpdateStrategy().endSpec().build();
        ds.getStatus().setUpdatedNumberScheduled(0);
        assertThat(ComponentReplicas.read(ds).pending()).isNull();
        assertThat(check(ds, BEFORE, null, null, null)).isEqualTo(new DaemonSetReadiness.Result(null, List.of()));

        ds.getSpec().getUpdateStrategy().setType("RollingUpdate");
        assertThat(ComponentReplicas.read(ds).pending()).isNotNull();
        assertThat(check(ds, BEFORE, null, null, null).waiting()).contains("更新");
    }

    /** 手动删除只放宽版本要求，离线节点身份和在线 Pod 就绪状态仍须逐个确认。 */
    @Test
    void onDeleteStillChecksOfflineIdentityAndOnlineReadiness() {
        DaemonSet ds = new DaemonSetBuilder(daemonSet(2, 1)).withNewSpec()
                .withNewUpdateStrategy().withType("OnDelete").endUpdateStrategy().endSpec().build();
        List<Node> nodes = List.of(node("n1", "True"), node("gpu", "Unknown"));
        Pod online = pod("n1", true, "old");
        List<Pod> pods = List.of(online, pod("gpu", false, "new"));
        ds.getStatus().setUpdatedNumberScheduled(1);
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, REVISIONS))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
        assertThat(check(ds, Map.of("gpu", "replaced"), () -> nodes, () -> pods, null).waiting()).isNotNull();
        online.getStatus().getConditions().getFirst().setStatus("False");
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, null).waiting()).contains("n1");
    }

    /** 控制器和 Pod 分开读取，更新数已满也不能用离线节点掩盖在线 Pod 的旧版本。 */
    @Test
    void reportedFullUpdateStillRequiresCurrentOnlineRevisionForExemption() {
        DaemonSet ds = daemonSet(2, 1);
        List<Node> nodes = List.of(node("n1", "True"), node("gpu", "Unknown"));
        Pod online = pod("n1", true, "old");
        List<Pod> pods = List.of(online, pod("gpu", false));
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, REVISIONS).waiting()).contains("n1", "更新");
        online.getMetadata().setLabels(null);
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, REVISIONS).waiting()).contains("n1");
        online.getMetadata().setLabels(Map.of("controller-revision-hash", "new"));
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, List::of).waiting()).contains("无法确认");
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, REVISIONS))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
    }

    @Test
    void threeAvailableWithOnePreExistingOfflineNodePassesAndReportsItsName() {
        List<Node> nodes =
                List.of(node("master", "True"), node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"));
        Pod unrelated = pod("master", false);
        unrelated.getMetadata().getOwnerReferences().getFirst().setUid("another-controller");
        List<Pod> pods = List.of(pod("master", true), pod("n1", true), pod("n2", true), pod("gpu", false), unrelated);
        assertThat(offlineNodes(nodes)).isEqualTo(BEFORE);
        assertThat(check(daemonSet(4, 3), BEFORE, () -> nodes, () -> pods, REVISIONS))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
    }

    @Test
    void offlineOnlyDaemonSetDoesNotBlockButRequiresExactPodAndNodeOwnership() {
        DaemonSet ds = daemonSet(1, 0);
        ds.getStatus().setUpdatedNumberScheduled(0);
        List<Node> nodes = List.of(node("gpu", "Unknown"), node("n1", "True"));
        Pod old = pod("gpu", false);
        old.getMetadata().setDeletionTimestamp("2026-01-01T00:00:00Z");
        assertThat(check(ds, BEFORE, () -> nodes, () -> List.of(old), null))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
        assertThat(check(ds, BEFORE, () -> nodes, List::of, null).waiting()).isNotNull();
        assertThat(check(ds, BEFORE, () -> nodes, () -> List.of(pod("n1", false)), null).waiting()).isNotNull();
        assertThat(check(ds, Map.of("gpu", "replaced"), () -> nodes, () -> List.of(old), null).waiting()).isNotNull();
    }

    @Test
    void unscheduledPodRequiresUnambiguousTargetOnExistingOfflineNode() {
        List<Node> nodes = List.of(node("gpu", "Unknown"));
        DaemonSet ds = daemonSet(1, 0);
        Pod pending = new PodBuilder(pod("gpu", false)).editSpec().withNodeName(null)
                .withNewAffinity().withNewNodeAffinity().withNewRequiredDuringSchedulingIgnoredDuringExecution()
                .addNewNodeSelectorTerm().addNewMatchField().withKey("metadata.name").withOperator("In")
                .withValues("gpu").endMatchField().endNodeSelectorTerm()
                .endRequiredDuringSchedulingIgnoredDuringExecution().endNodeAffinity().endAffinity().endSpec()
                .editStatus().withPhase("Pending").endStatus().build();
        assertThat(check(ds, BEFORE, () -> nodes, () -> List.of(pending), null).offline()).containsExactly("gpu");
        pending.getSpec().getAffinity().getNodeAffinity().getRequiredDuringSchedulingIgnoredDuringExecution()
                .getNodeSelectorTerms().getFirst().getMatchFields().getFirst().setValues(List.of("gpu", "n1"));
        assertThat(check(ds, BEFORE, () -> nodes, () -> List.of(pending), null).waiting()).isNotNull();
    }

    @Test
    void onlyTheOfflinePodMayStillRunAPreviousRevision() {
        DaemonSet ds = daemonSet(4, 3);
        ds.getStatus().setUpdatedNumberScheduled(3);
        List<Node> nodes =
                List.of(node("master", "True"), node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"));
        List<ControllerRevision> history =
                List.of(revision("other", 99, "unrelated"), revision("ds", 5, "new"), revision("ds", 4, "old"));
        List<Pod> pods = List.of(pod("master", true, "new"), pod("n1", true, "new"), pod("n2", true, "new"),
                pod("gpu", false, "old"));
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, () -> history))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, List::of).waiting()).isNotNull();
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods,
                () -> List.of(revision("ds", 5, "new"), revision("ds", 5, "ambiguous"))).waiting()).isNotNull();
        pods.get(3).getMetadata().setLabels(Map.of("controller-revision-hash", "new"));
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, () -> history).waiting()).isNotNull();
        pods.get(1).getMetadata().setLabels(Map.of("controller-revision-hash", "old"));
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, () -> history).waiting()).contains("n1");
        pods.get(1).getMetadata().setLabels(null);
        assertThat(check(ds, BEFORE, () -> nodes, () -> pods, () -> history).waiting()).contains("n1");
    }

    @Test
    void recoveredReplacedNewlyOfflineAndNotReadyNodesCannotBeExempted() {
        Node replaced = node("gpu", "Unknown");
        replaced.getMetadata().setUid("new-uid");
        Node recovered = new NodeBuilder(node("gpu", "True")).withNewSpec()
                .addNewTaint().withKey("node.kubernetes.io/unreachable").endTaint().endSpec().build();
        assertThat(offlineNodes(List.of(recovered, node("n", "False")))).isEmpty();
        for (Node other : List.of(replaced, recovered, node("gpu", "False"), node("new", "Unknown"))) {
            assertThat(check(daemonSet(2, 1), BEFORE, () -> List.of(node("n1", "True"), other),
                    () -> List.of(pod("n1", true), pod(other.getMetadata().getName(), false)), REVISIONS)
                    .waiting()).isNotNull();
        }
    }

    @Test
    void offlineNodeCannotHideAnOnlineFailureOrMissingPod() {
        List<Node> nodes =
                List.of(node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"), node("extra", "Unknown"));
        Map<String, String> before = offlineNodes(nodes);
        Pod ready = pod("n1", true);
        Pod down = pod("gpu", false);
        assertThat(check(daemonSet(3, 1), before, () -> nodes, () -> List.of(ready, down, pod("n2", false)),
                REVISIONS).waiting()).contains("n2");
        assertThat(check(daemonSet(3, 1), before, () -> nodes, () -> List.of(ready, down), REVISIONS)
                .waiting()).isNotNull();
        assertThat(check(daemonSet(3, 1), before, () -> nodes, () -> List.of(ready, down, down), REVISIONS)
                .waiting()).isNotNull();
        down.getMetadata().getOwnerReferences().getFirst().setController(false);
        assertThat(check(daemonSet(2, 1), before, () -> nodes, () -> List.of(ready, down), REVISIONS)
                .waiting()).isNotNull();
    }

    @Test
    void noExemptionForStaleStatusOldOnlinePodsOrUnavailableReadyReplicas() {
        DaemonSet stale = daemonSet(2, 1);
        stale.getStatus().setObservedGeneration(2L);
        DaemonSet old = daemonSet(2, 2);
        old.getStatus().setUpdatedNumberScheduled(1);
        DaemonSet notAvailable = daemonSet(2, 1);
        notAvailable.getStatus().setNumberReady(2);
        for (DaemonSet ds : List.of(stale, old, notAvailable)) {
            DaemonSetReadiness.Result result = check(ds, BEFORE, null, null, null);
            assertThat(result.waiting()).isNotNull();
            assertThat(result.offline()).isEmpty();
        }
    }
}
