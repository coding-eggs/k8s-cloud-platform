package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.gpu.GpuCapacity;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.*;
/** 结合节点设备清单与 ResourceSlice 的读取结果，判断 GPU 供给和配额约束。 */
public final class GpuQuotaRules {
    public static final String SPEC_LABEL = "platform.io/gpu-spec";
    private final Map<String, NodeGpuDTO.Resource> specs = new TreeMap<>();

    private final Map<String, Long> allocatable = new HashMap<>();
    /**
     * 查询指定规格在符合条件的节点上的可分配总量。
     *
     * @param id 不带资源前缀的规格标识
     * @return 供给清单未知时返回 null，清单已知但没有对应数量时返回 0
     */
    public Long allocatable(String id) { return supplyKnown ? allocatable.getOrDefault(id, 0L) : null; }

    private boolean supplyKnown = true;
    boolean supplyKnown() { return supplyKnown; }

    /**
     * 将节点数据和设备切片合并成配额规则，保留本次切片读取是否完整的信息。
     *
     * @param client 访问目标集群的客户端
     * @return 包含可用规格与供给可知状态的规则集合
     */
    public static GpuQuotaRules observe(KubernetesClient client) {
        List<NodeDTO> nodes = client.nodes().list().getItems().stream().map(new CoreV1NodeConverter()::revert).toList();
        boolean complete = DraInventory.populate(client,nodes);
        GpuQuotaRules rules = from(nodes);
        rules.supplyKnown = complete;
        return rules;
    }

    /**
     * 从节点汇总设备规格，仅累加符合供给条件的节点上已知的可分配量。
     *
     * @param nodes 已完成设备信息采集的节点
     * @return 按规格标识索引的配额规则
     * @throws IllegalStateException 同一标识对应不同产品或驱动时抛出
     */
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

    /** 同时核对规则中的设备规格与指定节点上的实际资源。 */
    public boolean supplies(String id, NodeDTO node) {
        return specs.containsKey(id) && node.getGpu() != null
                && node.getGpu().getResources().containsKey(DraInventory.PREFIX + id);
    }

    /** 列出规则中的资源标识。 */
    public Set<String> ids() { return Collections.unmodifiableSet(specs.keySet()); }
    /** 查找资源对应的产品型号。 */
    public String product(String id) { return specs.containsKey(id) ? specs.get(id).getProduct() : null; }
    /** 查询资源规格的标称显存容量。 */
    public Long nominalGb(String id) { return specs.containsKey(id) ? specs.get(id).getNominalGb() : null; }

    /**
     * 配额对应的产品、显存规格与状态。
     *
     * @param state 配额规格状态
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     */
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

    /** 仅接受当前清单中存在的规格，未知标识不能用于创建设备类。 */
    NodeGpuDTO.Resource requireSpec(String id) {
        if (id == null || !specs.containsKey(id)) {
            throw new IllegalArgumentException("未发现 DRA 整卡规格 " + id);
        }
        return specs.get(id);
    }

    /**
     * 先查找当前规格，再补上资源前缀并核对集群中的设备类。
     *
     * @param client 访问目标集群的客户端
     * @param id 不带资源前缀的规格标识
     * @throws IllegalArgumentException 清单中未发现该规格时抛出
     */
    public void ensureClass(KubernetesClient client, String id) {
        // 只为当前供给中能确认的规格补建设备类，已有同名对象必须通过归属和规格校验。
        DraInventory.ensureClass(client, DraInventory.PREFIX + id, requireSpec(id));
    }

    /** 空选择项不匹配。标签表达式和字段限制必须全部满足，字段只识别 metadata.name。 */
    static boolean matches(NodeDTO node, NodeSelectorTerm term) {
        if (term.getMatchExpressions().isEmpty() && term.getMatchFields().isEmpty()) {
            return false;
        }
        return term.getMatchExpressions().stream().allMatch(e -> matches(node.getLabels().get(e.getKey()),e))
                && term.getMatchFields().stream().allMatch(e -> "metadata.name".equals(e.getKey()) && matches(node.getName(),e));
    }

    /** 按选择器操作符匹配单个值，数值或边界解析失败时视为不匹配。 */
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
