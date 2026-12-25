package com.coding.k8sserver.controllers.cluster;

import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeSelector;
import io.fabric8.kubernetes.api.model.NodeSelectorRequirement;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.apps.ControllerRevision;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.DaemonSetStatus;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Supplier;

/** 仅当每个不可用副本都能归因于操作前已离线的同一节点时，允许带提示通过。 */
final class DaemonSetReadiness {
    private static final String REVISION_HASH = "controller-revision-hash";

    private DaemonSetReadiness() {}

    /**
     * 区分等待就绪与节点离线的检查结果。
     *
     * @param waiting 等待就绪的提示
     * @param offline 离线节点列表
     */
    record Result(String waiting, List<String> offline) {}

    private static Result waitFor(String reason) {
        return new Result(reason, List.of());
    }

    static Map<String, String> offlineNodes(List<Node> nodes) {
        HashMap<String, String> result = new HashMap<String, String>();
        for (Node node : nodes) {
            ObjectMeta meta = node.getMetadata();
            if (meta == null || meta.getDeletionTimestamp() != null || meta.getName() == null
                    || meta.getUid() == null || meta.getUid().isBlank()) {
                continue;
            }
            // 节点恢复时 unreachable 污点可能尚未移除，Ready=True/False 均不能按离线处理。
            if ("OFFLINE".equals(ComponentDiagnostics.nodeReason(node)) && (node.getStatus() == null
                    || node.getStatus().getConditions().stream().noneMatch(c ->
                    "Ready".equals(c.getType()) && !"Unknown".equals(c.getStatus())))) {
                result.put(meta.getName(), meta.getUid());
            }
        }
        return Map.copyOf(result);
    }

    /** 对照 DaemonSet 期望调度数与实际就绪情况判断进度。 */
    static Result check(DaemonSet ds, Map<String, String> before, Supplier<List<Node>> nodes,
                        Supplier<List<Pod>> pods, Supplier<List<ControllerRevision>> revisions) {
        if (ds == null || ds.getMetadata() == null || ds.getMetadata().getDeletionTimestamp() != null
                || ds.getStatus() == null) {
            return waitFor("等待控制器上报状态");
        }
        DaemonSetStatus status = ds.getStatus();
        Long generation = ds.getMetadata().getGeneration();
        if (generation == null || status.getObservedGeneration() == null || status.getObservedGeneration() < generation
                || status.getDesiredNumberScheduled() == null) {
            return waitFor("等待控制器处理最新配置");
        }
        int desired = status.getDesiredNumberScheduled();
        if (desired == 0) {
            return new Result(null, List.of());
        }
        if (!Objects.equals(status.getCurrentNumberScheduled(), desired)
                || !Objects.equals(status.getNumberMisscheduled(), 0)) {
            return waitFor("等待所有目标节点完成调度");
        }
        int available = Objects.requireNonNullElse(status.getNumberAvailable(), 0);
        int updated = Objects.requireNonNullElse(status.getUpdatedNumberScheduled(), 0);
        if (updated < available || updated > desired) {
            return waitFor("等待在线节点更新到当前版本");
        }
        if (!Objects.equals(status.getNumberReady(), available)
                || (status.getNumberUnavailable() != null && status.getNumberUnavailable() != desired - available)) {
            return waitFor("等待副本可用，当前 " + available + "/" + desired);
        }
        if (available == desired) {
            return new Result(null, List.of());
        }
        String uid = ds.getMetadata().getUid();
        if (uid == null || uid.isBlank() || before.size() < desired - available) {
            return waitFor("无法将所有不可用副本归因于原有离线节点");
        }

        List<Node> current = nodes.get();
        Map<String, String> offline = offlineNodes(current);
        HashSet<String> online = new HashSet<String>();
        for (Node node : current) {
            // 仅把未进入删除流程且 Ready 条件成立的节点纳入此项判断。
            if (node.getMetadata() != null && node.getMetadata().getDeletionTimestamp() == null
                    && node.getStatus() != null && node.getStatus().getConditions().stream()
                    .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()))) {
                online.add(node.getMetadata().getName());
            }
        }
        // 仅部分更新时才需要额外读取版本。全离线时仍须逐一核对每个副本的归属。
        String hash = null;
        if (available > 0 && updated < desired) {
            hash = currentHash(uid, revisions.get());
            if (hash == null || hash.isBlank()) {
                return waitFor("无法确认 DaemonSet 当前版本");
            }
        }
        int currentPods = 0;
        HashSet<String> seen = new HashSet<String>();
        TreeSet<String> ignored = new TreeSet<String>();
        for (Pod pod : pods.get()) {
            ObjectMeta meta = pod.getMetadata();
            if (!ownedBy(meta, uid)) {
                continue;
            }
            String node = targetNode(pod);
            PodStatus state = pod.getStatus();
            if (node == null || node.isBlank() || !seen.add(node)
                    || state == null || "Failed".equals(state.getPhase()) || "Succeeded".equals(state.getPhase())) {
                return waitFor("等待 Pod " + meta.getName() + " 完成调度或替换");
            }
            boolean currentPod = hash == null || meta.getLabels() != null && hash.equals(meta.getLabels().get(REVISION_HASH));
            if (currentPod) {
                currentPods++;
            }
            boolean ready = state.getConditions().stream()
                    .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
            // 离线节点上的旧 Pod 可能会一直停在 Terminating，在线节点必须完成替换。
            if (!ready && offline.containsKey(node) && offline.get(node).equals(before.get(node))) {
                ignored.add(node);
                continue;
            }
            if (!ready || !online.contains(node) || meta.getDeletionTimestamp() != null
                    || !node.equals(pod.getSpec().getNodeName())) {
                return waitFor("等待节点 " + node + " 及其 Pod " + meta.getName() + " 就绪");
            }
            if (!currentPod) {
                return waitFor("等待节点 " + node + " 的 Pod " + meta.getName() + " 更新到当前版本");
            }
        }
        if (seen.size() != desired || ignored.size() != desired - available || hash != null && currentPods != updated) {
            return waitFor("Pod 分布与控制器上报的副本状态不一致");
        }
        return new Result(null, List.copyOf(ignored));
    }

    private static boolean ownedBy(ObjectMeta meta, String uid) {
        return meta != null && meta.getOwnerReferences().stream().anyMatch(ref ->
                Boolean.TRUE.equals(ref.getController()) && uid.equals(ref.getUid()));
    }

    // DaemonSet 控制器会把当前模板（包括回滚时复用的模板）提升为最大 revision。
    private static String currentHash(String uid, List<ControllerRevision> revisions) {
        long latest = 0;
        String hash = null;
        for (ControllerRevision revision : revisions) {
            ObjectMeta meta = revision.getMetadata();
            if (!ownedBy(meta, uid)) {
                continue;
            }
            Long number = revision.getRevision();
            if (number == null) {
                return null;
            }
            if (number < latest) {
                continue;
            }
            hash = number == latest || meta.getDeletionTimestamp() != null || meta.getLabels() == null
                    ? null : meta.getLabels().get(REVISION_HASH);
            latest = number;
        }
        return hash;
    }

    // 尚未绑定的 DaemonSet Pod 由控制器通过唯一的 metadata.name 亲和条件指定目标节点。
    static String targetNode(Pod pod) {
        PodSpec spec = pod.getSpec();
        if (spec == null) {
            return null;
        }
        if (spec.getNodeName() != null && !spec.getNodeName().isBlank()) {
            return spec.getNodeName();
        }
        if (spec.getAffinity() == null || spec.getAffinity().getNodeAffinity() == null) {
            return null;
        }
        NodeSelector selector =
                spec.getAffinity().getNodeAffinity().getRequiredDuringSchedulingIgnoredDuringExecution();
        if (selector == null || selector.getNodeSelectorTerms().size() != 1) {
            return null;
        }
        List<NodeSelectorRequirement> fields = selector.getNodeSelectorTerms().getFirst().getMatchFields();
        if (fields.size() != 1) {
            return null;
        }
        NodeSelectorRequirement field = fields.getFirst();
        return "metadata.name".equals(field.getKey()) && "In".equals(field.getOperator()) && field.getValues().size() == 1
                ? field.getValues().getFirst() : null;
    }
}
