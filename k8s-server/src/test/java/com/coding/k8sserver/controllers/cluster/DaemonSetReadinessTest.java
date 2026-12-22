package com.coding.k8sserver.controllers.cluster;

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

import static com.coding.k8sserver.controllers.cluster.DaemonSetReadiness.check;
import static com.coding.k8sserver.controllers.cluster.DaemonSetReadiness.offlineNodes;
import static org.assertj.core.api.Assertions.assertThat;

class DaemonSetReadinessTest {
    private static final Map<String, String> BEFORE = Map.of("gpu", "gpu-uid");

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
        return new PodBuilder().withNewMetadata().withName("exporter-" + node)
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

    private static Pod pod(String node, boolean ready, String hash) {
        return new PodBuilder(pod(node, ready)).editMetadata().addToLabels("controller-revision-hash", hash)
                .endMetadata().build();
    }

    @Test
    void noExtraQueriesForHealthyOrZeroDesiredDaemonSets() {
        for (int desired : List.of(0, 4)) {
            assertThat(check(daemonSet(desired, desired), BEFORE, null, null, null))
                    .isEqualTo(new DaemonSetReadiness.Result(null, List.of()));
        }
    }

    @Test
    void threeAvailableWithOnePreExistingOfflineNodePassesAndReportsItsName() {
        var nodes = List.of(node("master", "True"), node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"));
        var unrelated = pod("master", false);
        unrelated.getMetadata().getOwnerReferences().getFirst().setUid("another-controller");
        var pods = List.of(pod("master", true), pod("n1", true), pod("n2", true), pod("gpu", false), unrelated);
        assertThat(offlineNodes(nodes)).isEqualTo(BEFORE);
        assertThat(check(daemonSet(4, 3), BEFORE, () -> nodes, () -> pods, null))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
    }

    @Test
    void offlineOnlyDaemonSetDoesNotBlockButRequiresExactPodAndNodeOwnership() {
        var ds = daemonSet(1, 0);
        ds.getStatus().setUpdatedNumberScheduled(0);
        var nodes = List.of(node("gpu", "Unknown"), node("n1", "True"));
        var old = pod("gpu", false);
        old.getMetadata().setDeletionTimestamp("2026-01-01T00:00:00Z");
        assertThat(check(ds, BEFORE, () -> nodes, () -> List.of(old), null))
                .isEqualTo(new DaemonSetReadiness.Result(null, List.of("gpu")));
        assertThat(check(ds, BEFORE, () -> nodes, List::of, null).waiting()).isNotNull();
        assertThat(check(ds, BEFORE, () -> nodes, () -> List.of(pod("n1", false)), null).waiting()).isNotNull();
        assertThat(check(ds, Map.of("gpu", "replaced"), () -> nodes, () -> List.of(old), null).waiting()).isNotNull();
    }

    @Test
    void unscheduledPodRequiresUnambiguousTargetOnExistingOfflineNode() {
        var nodes = List.of(node("gpu", "Unknown"));
        var ds = daemonSet(1, 0);
        var pending = new PodBuilder(pod("gpu", false)).editSpec().withNodeName(null)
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
        var ds = daemonSet(4, 3);
        ds.getStatus().setUpdatedNumberScheduled(3);
        var nodes = List.of(node("master", "True"), node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"));
        var history = List.of(revision("other", 99, "unrelated"), revision("ds", 5, "new"), revision("ds", 4, "old"));
        var pods = List.of(pod("master", true, "new"), pod("n1", true, "new"), pod("n2", true, "new"),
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
        var replaced = node("gpu", "Unknown");
        replaced.getMetadata().setUid("new-uid");
        var recovered = new NodeBuilder(node("gpu", "True")).withNewSpec()
                .addNewTaint().withKey("node.kubernetes.io/unreachable").endTaint().endSpec().build();
        assertThat(offlineNodes(List.of(recovered, node("n", "False")))).isEmpty();
        for (var other : List.of(replaced, recovered, node("gpu", "False"), node("new", "Unknown"))) {
            assertThat(check(daemonSet(2, 1), BEFORE, () -> List.of(node("n1", "True"), other),
                    () -> List.of(pod("n1", true), pod(other.getMetadata().getName(), false)), null).waiting()).isNotNull();
        }
    }

    @Test
    void offlineNodeCannotHideAnOnlineFailureOrMissingPod() {
        var nodes = List.of(node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"), node("extra", "Unknown"));
        var before = offlineNodes(nodes);
        var ready = pod("n1", true);
        var down = pod("gpu", false);
        assertThat(check(daemonSet(3, 1), before, () -> nodes, () -> List.of(ready, down, pod("n2", false)), null)
                .waiting()).contains("n2");
        assertThat(check(daemonSet(3, 1), before, () -> nodes, () -> List.of(ready, down), null).waiting()).isNotNull();
        assertThat(check(daemonSet(3, 1), before, () -> nodes, () -> List.of(ready, down, down), null).waiting()).isNotNull();
        down.getMetadata().getOwnerReferences().getFirst().setController(false);
        assertThat(check(daemonSet(2, 1), before, () -> nodes, () -> List.of(ready, down), null).waiting()).isNotNull();
    }

    @Test
    void noExemptionForStaleStatusOldOnlinePodsOrUnavailableReadyReplicas() {
        var stale = daemonSet(2, 1);
        stale.getStatus().setObservedGeneration(2L);
        var old = daemonSet(2, 2);
        old.getStatus().setUpdatedNumberScheduled(1);
        var notAvailable = daemonSet(2, 1);
        notAvailable.getStatus().setNumberReady(2);
        for (var ds : List.of(stale, old, notAvailable)) {
            var result = check(ds, BEFORE, null, null, null);
            assertThat(result.waiting()).isNotNull();
            assertThat(result.offline()).isEmpty();
        }
    }
}
