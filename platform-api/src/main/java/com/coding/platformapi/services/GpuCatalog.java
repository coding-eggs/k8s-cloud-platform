package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.NodeDTO;
import java.util.*;

/** Cluster-local catalog built from the same unfiltered node observation as the inventory table. */
public record GpuCatalog(List<NodeDTO> nodes, List<Spec> specs) {
    public record Supply(String node, Map<String, String> selector, String resourceKey, Long measuredMiB) {}
    public record Spec(String id, String product, long nominalGb, List<Supply> supply, Long allocatable,
                       Long remaining, String quotaMode) {}

    private static boolean supportedRuntime(NodeDTO n) {
        return "linux".equalsIgnoreCase(n.getOs()) && n.getContainerRuntimeVersion() != null
                && n.getContainerRuntimeVersion().startsWith("containerd://");
    }

    public static GpuCatalog from(List<NodeDTO> nodes) {
        Map<String, List<NodeDTO>> groups = new TreeMap<>();
        Map<String, Set<String>> keyUsers = new HashMap<>();
        for (var n : nodes) {
            var g = n.getGpu();
            if (n.getExtendedResourceKeys() != null) {
                for (var key : n.getExtendedResourceKeys()) {
                    String spec = g != null && g.getResources().containsKey(key) ? g.getSpecId() : null;
                    keyUsers.computeIfAbsent(key, unused -> new HashSet<>()).add(spec);
                }
            }
            if (g == null) continue;
            g.getResources().keySet().forEach(k -> keyUsers.computeIfAbsent(k, unused -> new HashSet<>()).add(g.getSpecId()));
            if (g.getSpecId() == null) continue;
            if (!supportedRuntime(n)) {
                g.getReasons().add("尚未确认 Linux 和 containerd 基线，暂不计入整卡目录");
                continue;
            }
            boolean overlaps = nodes.stream().anyMatch(other -> other.getLabels() != null
                    && other.getLabels().entrySet().containsAll(g.getSelector().entrySet())
                    && (!supportedRuntime(other) || other.getGpu() == null || !g.getSpecId().equals(other.getGpu().getSpecId())));
            if (overlaps) g.getReasons().add("规格选择器同时命中其他模式或规格，请配置可区分的整卡池标签");
            else groups.computeIfAbsent(g.getSpecId(), unused -> new ArrayList<>()).add(n);
        }
        List<Spec> specs = new ArrayList<>();
        groups.forEach((id, group) -> {
            var first = group.getFirst().getGpu();
            List<Supply> supply = new ArrayList<>();
            long total = 0, free = 0;
            boolean knownTotal = true, knownFree = true;
            Set<String> keys = new HashSet<>();
            for (var n : group) {
                var g = n.getGpu();
                var entry = g.getResources().entrySet().iterator().next();
                String key = entry.getKey();
                keys.add(key);
                supply.add(new Supply(n.getName(), Map.copyOf(g.getSelector()), key, g.getMemoryMiB()));
                if (!"True".equals(n.getStatus()) || Boolean.TRUE.equals(n.getUnschedulable())) continue;
                var resource = entry.getValue();
                if (resource.getAllocatable() == null) knownTotal = false;
                else total += resource.getAllocatable();
                if (resource.getRemaining() == null) knownFree = false;
                else free += resource.getRemaining();
            }
            supply.sort(Comparator.comparing(Supply::node));
            String key = keys.iterator().next();
            boolean nativeQuota = keys.size() == 1 && !"nvidia.com/gpu".equals(key) && keyUsers.get(key).size() == 1;
            specs.add(new Spec(id, first.getProduct(), first.getNominalGb(), supply,
                    knownTotal ? total : null, knownFree ? free : null, nativeQuota ? "NATIVE_KEY" : "TOTAL_ONLY"));
        });
        return new GpuCatalog(nodes, specs);
    }
}
