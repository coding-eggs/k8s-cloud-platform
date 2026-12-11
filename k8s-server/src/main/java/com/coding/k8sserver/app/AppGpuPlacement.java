package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row;
import com.coding.k8score.operations.core.GpuQuotaRules;
import java.util.*;

/** Intersect user placement with all the approved pools. Each generated term proves the complete pool selector. */
final class AppGpuPlacement {
    private AppGpuPlacement() {}
    static final String REQUIRED = "requiredDuringSchedulingIgnoredDuringExecution";

    static void constrain(Map<String, Object> workload, Row row) {
        var labels = map(workload.get("podLabels"));
        Object existing = labels.put(GpuQuotaRules.SPEC_LABEL, row.specId());
        if (existing != null && !existing.equals(row.specId())) throw conflict(row);
        workload.put("podLabels", labels);
        var selector = map(workload.get("nodeSelector"));
        var affinity = map(workload.get("affinity"));
        var node = map(affinity.get("nodeAffinity"));
        var required = map(node.get(REQUIRED));
        List<?> terms = required.isEmpty() ? List.of(Map.of()) : list(required.get("nodeSelectorTerms"));
        List<Map<String,Object>> merged = new ArrayList<>();
        var pools = row.selectors().stream().map(TreeMap::new).distinct()
                .sorted(Comparator.comparing(Map::toString)).toList();
        for (var term : terms) {
            var user = map(term);
            if (!required.isEmpty() && list(user.get("matchExpressions")).isEmpty()
                    && list(user.get("matchFields")).isEmpty()) continue;
            for (var pool : pools) {
                if (pool.isEmpty() || pool.entrySet().stream().anyMatch(e -> selector.containsKey(e.getKey())
                        && !e.getValue().equals(selector.get(e.getKey())))) continue;
                var expressions = new ArrayList<>(list(user.get("matchExpressions")));
                if (expressions.stream().anyMatch(e -> conflicts(map(e), pool))) continue;
                List<Object> combined = new ArrayList<>(expressions);
                pool.forEach((key, value) -> {
                    var requirement = Map.of("key", key, "operator", "In", "values", List.of(value));
                    if (!combined.contains(requirement)) combined.add(requirement);
                });
                var branch = new LinkedHashMap<>(user);
                branch.put("matchExpressions", combined);
                merged.add(branch);
            }
        }
        if (merged.isEmpty()) throw conflict(row);
        node.put(REQUIRED, Map.of("nodeSelectorTerms", merged));
        affinity.put("nodeAffinity", node);
        workload.put("affinity", affinity);
    }

    private static boolean conflicts(Map<String,Object> exp, Map<String,String> pool) {
        String value = pool.get(exp.get("key"));
        if (value == null) return false;
        var values = list(exp.get("values"));
        return switch (String.valueOf(exp.get("operator"))) {
            case "In" -> !values.contains(value);
            case "NotIn" -> values.contains(value);
            case "DoesNotExist" -> true;
            case "Gt", "Lt" -> {
                try {
                    long threshold = Long.parseLong(String.valueOf(values.getFirst()));
                    long number = Long.parseLong(value);
                    yield "Gt".equals(exp.get("operator")) ? number <= threshold : number >= threshold;
                } catch (NumberFormatException | NoSuchElementException e) {
                    yield true;
                }
            }
            default -> false;
        };
    }

    private static IllegalArgumentException conflict(Row row) {
        return new IllegalArgumentException("主容器 GPU 规格 " + row.specId()
                + " 缺少可用的整卡池硬约束，请核对节点标签与现有调度条件");
    }

    @SuppressWarnings("unchecked")
    static Map<String,Object> map(Object value) {
        return value instanceof Map<?,?> m ? new LinkedHashMap<>((Map<String,Object>) m) : new LinkedHashMap<>();
    }
    static List<?> list(Object value) { return value instanceof List<?> l ? l : List.of(); }
}
