package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.gpu.GpuCapacity;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.*;
public final class GpuQuotaRules {
    public static final String SPEC_LABEL = "platform.io/gpu-spec";
    private final Map<String, NodeGpuDTO.Resource> specs = new TreeMap<>();

    private final Map<String, Long> allocatable = new HashMap<>();
    public Long allocatable(String id) { return supplyKnown ? allocatable.getOrDefault(id, 0L) : null; }

    private boolean supplyKnown = true;
    boolean supplyKnown() { return supplyKnown; }

    public static GpuQuotaRules observe(KubernetesClient client) {
        List<NodeDTO> nodes = client.nodes().list().getItems().stream().map(new CoreV1NodeConverter()::revert).toList();
        boolean complete = DraInventory.populate(client,nodes);
        GpuQuotaRules rules = from(nodes);
        rules.supplyKnown = complete;
        return rules;
    }

    public static GpuQuotaRules from(List<NodeDTO> nodes) {
        GpuQuotaRules rules = new GpuQuotaRules();
        for (NodeDTO node : nodes) {
            if (node.getGpu() == null) {
                continue;
            }
            boolean eligible = GpuCapacity.contributes(node);
            node.getGpu().getResources().forEach((key,resource) -> {
                if (!key.startsWith(DraInventory.PREFIX)) {
                    return;
                }
                String id = key.substring(DraInventory.PREFIX.length());
                if (eligible && resource.getAllocatable() != null) {
                    rules.allocatable.merge(id, resource.getAllocatable(), Math::addExact);
                }
                NodeGpuDTO.Resource prior = rules.specs.putIfAbsent(id,resource);
                if (prior != null && (!Objects.equals(prior.getProduct(),resource.getProduct())
                        || !Objects.equals(prior.getDriver(),resource.getDriver()))) {
                    throw new IllegalStateException("DRA 规格名称冲突 " + id);
                }
            });
        }
        return rules;
    }

    public boolean supplies(String id, NodeDTO node) {
        return specs.containsKey(id) && node.getGpu() != null
                && node.getGpu().getResources().containsKey(DraInventory.PREFIX + id);
    }

    public Set<String> ids() { return Collections.unmodifiableSet(specs.keySet()); }
    public String product(String id) { return specs.containsKey(id) ? specs.get(id).getProduct() : null; }
    public Long nominalGb(String id) { return specs.containsKey(id) ? specs.get(id).getNominalGb() : null; }

    public record QuotaSpec(String state, String product, Long nominalGb) {}

    /** 一次读取 DeviceClass。已退役规格只补充展示信息，不加入供给。 */
    public Map<String, QuotaSpec> describe(KubernetesClient client, Set<String> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, GenericKubernetesResource> classes = DraInventory.readClasses(client);
        HashMap<String, QuotaSpec> result = new HashMap<String, QuotaSpec>();
        for (String id : ids) {
            NodeGpuDTO.Resource spec = specs.get(id);
            String state = spec == null ? "UNAVAILABLE" : DraInventory.classState(classes, id, spec);
            if (spec == null && classes != null) {
                spec = GpuDeviceClassOperations.historicalSpec(classes.get(id));
            }
            result.put(id, new QuotaSpec(state, spec == null ? null : spec.getProduct(),
                    spec == null ? null : spec.getNominalGb()));
        }
        return result;
    }

    NodeGpuDTO.Resource requireSpec(String id) {
        if (id == null || !specs.containsKey(id)) {
            throw new IllegalArgumentException("未发现 DRA 整卡规格 " + id);
        }
        return specs.get(id);
    }

    public void ensureClass(KubernetesClient client, String id) {
        DraInventory.ensureClass(client, DraInventory.PREFIX + id, requireSpec(id));
    }

    static boolean matches(NodeDTO node, NodeSelectorTerm term) {
        if (term.getMatchExpressions().isEmpty() && term.getMatchFields().isEmpty()) {
            return false;
        }
        return term.getMatchExpressions().stream().allMatch(e -> matches(node.getLabels().get(e.getKey()),e))
                && term.getMatchFields().stream().allMatch(e -> "metadata.name".equals(e.getKey()) && matches(node.getName(),e));
    }

    private static boolean matches(String value, NodeSelectorRequirement e) {
        return switch (e.getOperator()) {
            case "Exists" -> value != null;
            case "DoesNotExist" -> value == null;
            case "In" -> value != null && e.getValues().contains(value);
            case "NotIn" -> value == null || !e.getValues().contains(value);
            case "Gt", "Lt" -> {
                try {
                    long n = Long.parseLong(value), bound = Long.parseLong(e.getValues().getFirst());
                    yield "Gt".equals(e.getOperator()) ? n > bound : n < bound;
                } catch (NumberFormatException | NoSuchElementException ex) { yield false; }
            }
            default -> false;
        };
    }
}
