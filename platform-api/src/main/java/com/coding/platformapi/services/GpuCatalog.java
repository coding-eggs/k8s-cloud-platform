package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.NodeDTO;
import java.util.*;

/** Cluster-local catalog built from the same unfiltered node observation as the inventory table. */
public record GpuCatalog(List<NodeDTO> nodes, List<Spec> specs) {
    public record Supply(String node, String resourceKey, Long measuredMiB) {}
    public record Spec(String id, String product, long nominalGb, List<Supply> supply, Long allocatable,
                       Long remaining, String quotaMode) {}

    private static boolean supportedRuntime(NodeDTO n) {
        return "linux".equalsIgnoreCase(n.getOs()) && n.getContainerRuntimeVersion() != null
                && n.getContainerRuntimeVersion().matches("(containerd|cri-o|crio)://.+");
    }

    public static GpuCatalog from(List<NodeDTO> nodes) {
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
            specs.add(new Spec(id,first.getProduct(),first.getNominalGb(),supply,total,known ? free : null,"DRA"));
        });
        return new GpuCatalog(nodes, specs);
    }
}
