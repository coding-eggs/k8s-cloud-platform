package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodePodStatDTO;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

final class GpuPodInventory {
    private GpuPodInventory() {}

    static Map<String, Long> requests(Pod pod) {
        Map<String, Long> sidecars = new HashMap<>();
        Map<String, Long> peak = new HashMap<>();
        for (Container init : pod.getSpec().getInitContainers()) {
            var stage = new HashMap<>(sidecars);
            add(stage, init);
            if ("Always".equals(init.getRestartPolicy())) sidecars = stage;
            stage.forEach((key, value) -> peak.merge(key, value, Long::max));
        }
        for (Container app : pod.getSpec().getContainers()) add(sidecars, app);
        sidecars.forEach((key, value) -> peak.merge(key, value, Long::max));
        pod.getSpec().getOverhead().forEach((key, value) -> {
            if (key.contains("/")) peak.merge(key, value.getNumericalAmount().longValueExact(), Long::sum);
        });
        return peak;
    }

    private static void add(Map<String, Long> sum, Container c) {
        if (c.getResources() == null) return;
        var values = new HashMap<String, Quantity>(c.getResources().getLimits());
        values.putAll(c.getResources().getRequests());
        values.forEach((key, value) -> {
            if (key.contains("/")) sum.merge(key, value.getNumericalAmount().longValueExact(), Long::sum);
        });
    }

    static void bindings(Pod pod, Map<String, java.util.Set<String>> byKey) {
        if (pod.getMetadata() == null || pod.getMetadata().getNamespace() == null || pod.getMetadata().getName() == null) return;
        String prefix = pod.getMetadata().getNamespace() + "/" + pod.getMetadata().getName() + "/";
        var containers = new java.util.ArrayList<>(pod.getSpec().getContainers());
        containers.addAll(pod.getSpec().getInitContainers());
        for (var container : containers) {
            var requests = new HashMap<String, Long>();
            add(requests, container);
            requests.forEach((key, count) -> {
                if (count > 0) byKey.computeIfAbsent(key, unused -> new java.util.TreeSet<>()).add(prefix + container.getName());
            });
        }
    }

    private static String component(Pod p) {
        if (p.getMetadata() == null || p.getSpec() == null || p.getSpec().getNodeName() == null
                || p.getStatus() == null || !"Running".equals(p.getStatus().getPhase())
                || p.getMetadata().getDeletionTimestamp() != null) return null;
        for (var c : p.getStatus().getContainerStatuses()) {
            if (!Boolean.TRUE.equals(c.getReady())) continue;
            if ("nvidia-driver-ctr".equals(c.getName())) return "driver";
            if ("nvidia-container-toolkit-ctr".equals(c.getName())) return "toolkit";
        }
        return null;
    }

    static void observeOperands(KubernetesClient client, List<Pod> pods, List<NodePodStatDTO> stats) {
        var candidates = pods.stream().filter(p -> component(p) != null).toList();
        if (candidates.isEmpty()) return;
        try {
            observeOperands(candidates, client.apps().daemonSets().inAnyNamespace().list().getItems(), stats);
        } catch (KubernetesClientException ignored) {
            // Operand evidence is optional for the inventory endpoint.
        }
    }

    static void observeOperands(List<Pod> pods, List<DaemonSet> daemonSets, List<NodePodStatDTO> stats) {
        Map<String, String> controllers = new HashMap<>();
        for (var ds : daemonSets) {
            var m = ds.getMetadata();
            if (m.getUid() != null && m.getOwnerReferences().stream().anyMatch(o -> o.getApiVersion() != null
                    && o.getApiVersion().startsWith("nvidia.com/") && ("ClusterPolicy".equals(o.getKind())
                    || "NVIDIADriver".equals(o.getKind())))) controllers.put(m.getUid(), m.getNamespace() + "/" + m.getName());
        }
        Map<String, NodePodStatDTO> byNode = new HashMap<>();
        Map<String, Set<String>> toolkitVersions = new HashMap<>();
        stats.forEach(stat -> byNode.put(stat.getNodeName(), stat));
        for (var pod : pods) {
            if (component(pod) == null) continue;
            var stat = byNode.get(pod.getSpec().getNodeName());
            for (var owner : pod.getMetadata().getOwnerReferences()) {
                String ds = controllers.get(owner.getUid());
                if (stat == null || ds == null || !Boolean.TRUE.equals(owner.getController())
                        || !"DaemonSet".equals(owner.getKind())
                        || !ds.equals(pod.getMetadata().getNamespace() + "/" + owner.getName())) continue;
                if (stat.getGpuOperands() == null) stat.setGpuOperands(new HashMap<>());
                String operand = component(pod);
                stat.getGpuOperands().put(operand, ds + " → " + pod.getMetadata().getName());
                if ("toolkit".equals(operand)) {
                    String tag = pod.getStatus().getContainerStatuses().stream().filter(c -> Boolean.TRUE.equals(c.getReady())
                            && "nvidia-container-toolkit-ctr".equals(c.getName()) && c.getImage() != null)
                            .map(c -> c.getImage().split("@", 2)[0])
                            .filter(image -> image.matches(".*/container-toolkit:v?[0-9][^@]*"))
                            .map(image -> image.substring(image.lastIndexOf(':') + 1)).findFirst().orElse("");
                    toolkitVersions.computeIfAbsent(stat.getNodeName(), unused -> new HashSet<>()).add(tag);
                }
            }
        }
        toolkitVersions.forEach((name, versions) -> {
            var operands = byNode.get(name).getGpuOperands();
            if (versions.size() > 1) operands.put("toolkitVersionConflict", "true");
            else if (!versions.contains("")) operands.put("toolkitVersion", versions.iterator().next());
        });
    }
}
