package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import java.util.*;

/** Cluster-local catalog built from the same unfiltered node observation as the inventory table. */
public record GpuCatalog(List<NodeDTO> nodes, List<Spec> specs) {
    public record Supply(String node, String resourceKey, Long measuredMiB) {}
    public record Binding(String node, String namespace, String pod, String container) {}
    public record Spec(String id, String product, long nominalGb, List<Supply> supply, Long allocatable,
                       Long remaining, String quotaMode, GpuDeviceClass.Summary deviceClass, List<Binding> bindings) {}

    private static boolean supportedRuntime(NodeDTO n) {
        return "linux".equalsIgnoreCase(n.getOs()) && n.getContainerRuntimeVersion() != null
                && n.getContainerRuntimeVersion().matches("(containerd|cri-o|crio)://.+");
    }

    public static GpuCatalog from(List<NodeDTO> nodes) {
        return from(nodes, Map.of(), null);
    }

    static GpuCatalog from(List<NodeDTO> nodes, Map<String, GpuDeviceClass.Summary> classes,
                           Map<String, NodePodStatDTO> stats) {
        Map<String, List<Binding>> bindings = new HashMap<>();
        if (stats != null) {
            for (var stat : stats.values()) {
                if (stat.getDeviceContainers() == null) continue;
                stat.getDeviceContainers().forEach((key, refs) -> {
                    for (String ref : refs) {
                        var parts = ref.split("/", 3);
                        if (parts.length == 3) bindings.computeIfAbsent(key, ignored -> new ArrayList<>())
                                .add(new Binding(stat.getNodeName(), parts[0], parts[1], parts[2]));
                    }
                });
            }
            bindings.values().forEach(rows -> rows.sort(Comparator.comparing(Binding::namespace)
                    .thenComparing(Binding::pod).thenComparing(Binding::container)));
        }
        Map<String,List<NodeDTO>> groups = new TreeMap<>();
        for (var n : nodes) {
            if (n.getGpu()==null || !supportedRuntime(n)) continue;
            for (var key : n.getGpu().getResources().keySet()) {
                if (key.startsWith(com.coding.common.models.k8s.dto.GpuNamespaceQuota.RESOURCE_PREFIX))
                    groups.computeIfAbsent(key,k -> new ArrayList<>()).add(n);
            }
        }
        List<Spec> specs = new ArrayList<>();
        groups.forEach((key,group) -> {
            String id = key.substring(key.indexOf('/')+1);
            var first = group.getFirst().getGpu().getResources().get(key);
            var supply = new ArrayList<Supply>();
            long total = 0, free = 0;
            boolean known = true;
            for (var node : group) {
                var r = node.getGpu().getResources().get(key);
                supply.add(new Supply(node.getName(),key,r.getMemoryMiB()));
                if (!"True".equals(node.getStatus()) || Boolean.TRUE.equals(node.getUnschedulable())) continue;
                if (r.getAllocatable()!=null) total += r.getAllocatable();
                if (r.getRemaining()==null) known = false;
                else free += r.getRemaining();
            }
            supply.sort(Comparator.comparing(Supply::node));
            specs.add(new Spec(id,first.getProduct(),first.getNominalGb(),supply,total,known ? free : null,"DRA",
                    classes.get(id), stats == null ? null : bindings.getOrDefault(key, List.of())));
        });
        return new GpuCatalog(nodes, specs);
    }
}
