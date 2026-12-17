package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.*;
import java.util.regex.Pattern;

/** A snapshot of the whole cluster. Absence, ambiguous mappings and unobserved keys fail closed. */
public final class GpuQuotaRules {
    public static final String SPEC_LABEL = "platform.io/gpu-spec";
    public static final String GENERIC = "nvidia.com/gpu";
    private static final String POOL = "platform.node-restriction.kubernetes.io/gpu-pool";
    private static final String SINGLE = "platform.node-restriction.kubernetes.io/gpu-single-spec";
    private static final Pattern PRODUCT_MEMORY = Pattern.compile("(?:^|[-_ ])([0-9]{1,3})GB(?=$|[-_ ])",Pattern.CASE_INSENSITIVE);
    private record Supply(NodeDTO node, String id, String key, Map<String,String> selector) {}
    private final Map<String,List<Supply>> supplies = new TreeMap<>();
    private final Map<String,String> keys = new TreeMap<>();
    private final Set<String> gpuKeys = new TreeSet<>(Set.of(GENERIC));
    private final Set<String> otherKeys = new TreeSet<>();

    public static GpuQuotaRules observe(KubernetesClient client) {
        var converter = new CoreV1NodeConverter();
        return from(client.nodes().list().getItems().stream().map(converter::revert).toList());
    }

    public static GpuQuotaRules from(List<NodeDTO> nodes) { return new GpuQuotaRules(nodes); }

    private GpuQuotaRules(List<NodeDTO> nodes) {
        var candidates = new ArrayList<Supply>();
        var byNode = new IdentityHashMap<NodeDTO,Supply>();
        var unverified = new HashSet<String>();
        for (var node : nodes) {
            if (node.getExtendedResourceKeys() != null) for (String key : node.getExtendedResourceKeys()) {
                otherKeys.add(key);
                if (node.getLabels() == null || !"true".equals(node.getLabels().get(nonGpuLabel(key)))) unverified.add(key);
            }
            var gpu = node.getGpu();
            if (gpu == null) continue;
            gpuKeys.addAll(gpu.getResources().keySet());
            Supply supply = identifiable(node, gpu);
            if (supply != null) {
                candidates.add(supply);
                byNode.put(node,supply);
            }
        }
        otherKeys.removeAll(unverified);
        otherKeys.removeIf(key -> key.startsWith("nvidia.com/") || gpuKeys.contains(key));
        for (var s : candidates) {
            boolean ambiguous = nodes.stream().filter(n -> includes(n.getLabels(),s.selector()))
                    .anyMatch(n -> !equivalent(s,byNode.get(n)));
            if (!GENERIC.equals(s.key())) {
                ambiguous |= nodes.stream().filter(n -> n.getExtendedResourceKeys() != null && n.getExtendedResourceKeys().contains(s.key())
                                || n.getGpu() != null && n.getGpu().getResources().containsKey(s.key()))
                        .anyMatch(n -> !equivalent(s,byNode.get(n)));
            }
            if (!ambiguous) supplies.computeIfAbsent(s.id(), unused -> new ArrayList<>()).add(s);
        }
        // A catalog item with multiple physical accounting keys has no single enforceable native upper bound.
        supplies.entrySet().removeIf(e -> e.getValue().stream().map(Supply::key).distinct().count() != 1);
        supplies.forEach((id,group) -> keys.put(id,group.getFirst().key()));
    }

    /** Kubelet-restricted per-resource attestation, required on every node advertising that key. */
    private static String nonGpuLabel(String key) {
        int slash = key.indexOf('/');
        if (slash < 1) return "";
        return "non-gpu." + key.substring(0,slash) + ".node-restriction.kubernetes.io/" + key.substring(slash + 1);
    }

    private static boolean equivalent(Supply expected,Supply observed) {
        return observed != null && expected.id().equals(observed.id()) && expected.key().equals(observed.key());
    }

    private static Supply identifiable(NodeDTO node, NodeGpuDTO gpu) {
        if (!"linux".equals(node.getOs()) || node.getContainerRuntimeVersion() == null
                || !node.getContainerRuntimeVersion().startsWith("containerd://") || !"WHOLE".equals(gpu.getMode())
                || gpu.getSpecId() == null || gpu.getNominalGb() == null || gpu.getResources().size() != 1
                || gpu.getProduct() == null || gpu.getProduct().toLowerCase(Locale.ROOT).contains("mixed")
                || !consistentMemory(gpu) || !gpu.getProduct().equals(gpu.getSelector().get("nvidia.com/gpu.product"))
                || !includes(node.getLabels(),gpu.getSelector())) return null;
        var entry = gpu.getResources().entrySet().iterator().next();
        var resource = entry.getValue();
        if (resource.getCapacity() == null || resource.getCapacity() < 1 || resource.getAllocatable() == null
                || resource.getAllocatable() > resource.getCapacity()) return null;
        var selector = hardwareSelector(gpu.getSelector());
        if (resource.getCapacity() > 1) {
            if (!"true".equals(node.getLabels().get(SINGLE))) return null;
            selector.put(SINGLE,"true");
        }
        return new Supply(node, gpu.getSpecId(),entry.getKey(),Map.copyOf(selector));
    }

    // 仅处理平台生成的规格选择器。用户提交的 nodeSelector 和亲和条件仍须原样匹配。
    private static Map<String,String> hardwareSelector(Map<String,String> selector) {
        var hardware = new TreeMap<>(selector);
        hardware.remove(POOL);
        return hardware;
    }

    /** 已批规格只能使用原资源键和执行方式。Pod 调度条件另按当前节点逐分支验证。 */
    public boolean matchesGrant(String specId, String resourceKey, String mode) {
        return resourceKey != null && resourceKey.equals(keys.get(specId))
                && (GENERIC.equals(resourceKey) ? "ADMISSION" : "NATIVE_KEY").equals(mode);
    }

    private static boolean consistentMemory(NodeGpuDTO gpu) {
        var productMemory = PRODUCT_MEMORY.matcher(gpu.getProduct());
        while (productMemory.find()) {
            if (gpu.getNominalGb() != Long.parseLong(productMemory.group(1))) return false;
        }
        return gpu.getNominalGb() > 0 && (gpu.getMemoryMiB() == null || gpu.getMemoryMiB() <= gpu.getNominalGb() * 1024);
    }

    private static boolean includes(Map<String,String> labels, Map<String,String> subset) {
        return labels != null && labels.entrySet().containsAll(subset.entrySet());
    }

    public Map<String,String> modes(boolean admissionReady) {
        var result = new TreeMap<String,String>();
        keys.forEach((id,key) -> result.put(id, GENERIC.equals(key) ? (admissionReady ? "ADMISSION" : "TOTAL_ONLY") : "NATIVE_KEY"));
        return result;
    }

    public String product(String id) { return supplies.containsKey(id) ? supplies.get(id).getFirst().node().getGpu().getProduct() : null; }
    public Long nominalGb(String id) { return supplies.containsKey(id) ? supplies.get(id).getFirst().node().getGpu().getNominalGb() : null; }

    public boolean supplies(String id, NodeDTO node) {
        return supplies.getOrDefault(id,List.of()).stream().anyMatch(s -> s.node() == node);
    }

    public Map<String,String> resourceKeys() { return Map.copyOf(keys); }
    public List<Map<String,String>> selectors(String specId) {
        return supplies.getOrDefault(specId,List.of()).stream().map(Supply::selector).distinct().toList();
    }
    Set<String> otherResourceKeys() { return Set.copyOf(otherKeys); }

    public Map<String,Long> hardLimits(Map<String,Long> approved) {
        return hardLimits(approved,keys);
    }

    // 额度按批准时的资源键计算。节点暂时缺席时，仍须保留原有上限。
    public Map<String,Long> hardLimits(Map<String,Long> approved, Map<String,String> grantedKeys) {
        var hard = new TreeMap<String,Long>();
        gpuKeys.forEach(k -> hard.put("requests." + k,0L));
        approved.forEach((id,limit) -> {
            if (grantedKeys.get(id) == null || !grantedKeys.get(id).contains("/") || limit == null || limit < 0)
                throw new IllegalArgumentException("额度缺少有效的整卡规格或非负整数上限：" + id);
            hard.merge("requests." + grantedKeys.get(id),limit,Math::addExact);
        });
        return hard;
    }

    /** 仅供已有 UID 预占对账。核对实际设备请求和原规格，不能用于新 Pod 或绑定授权。 */
    public Map<String,Long> recordedUsage(Pod pod, String specId, String resourceKey) {
        var request = deviceRequest(pod,resourceKey);
        var label = pod.getMetadata().getLabels().get(SPEC_LABEL);
        if (request == null || !resourceKey.equals(request.key())
                || (GENERIC.equals(resourceKey) || label != null) && !specId.equals(label))
            throw new IllegalArgumentException("Pod 规格或设备键与 GPU 预占不一致");
        return Map.of(specId,request.count());
    }

    public Map<String,Long> classify(Pod pod) { return classify(pod,false,null); }
    public Map<String,Long> classifyExisting(Pod pod) { return classify(pod,true,null); }

    public void checkBinding(Pod pod, String targetNode, String username) {
        var request = classify(pod,true,null);
        if (request.isEmpty()) return;
        if (!"system:kube-scheduler".equals(username) || targetNode == null || targetNode.isBlank())
            throw new IllegalArgumentException("GPU Pod 只允许由可信调度器绑定到具体节点");
        classify(pod,true,targetNode);
    }

    private Map<String,Long> classify(Pod pod, boolean existing, String bindingTarget) {
        try {
            return classifyRequests(pod,existing,bindingTarget);
        } catch (ArithmeticException malformed) {
            throw new IllegalArgumentException("设备数量必须是范围内的整数",malformed);
        }
    }

    private record DeviceRequest(String key, long count) {}

    // 预占核对和新 Pod 共用设备计量及容器校验。只有预占允许设备键已从节点目录中消失。
    private DeviceRequest deviceRequest(Pod pod, String recordedKey) {
        if (pod == null || pod.getSpec() == null) throw new IllegalArgumentException("缺少 PodSpec");
        var spec = pod.getSpec();
        if (!spec.getResourceClaims().isEmpty() || unsupported(spec.getResources())
                || spec.getEphemeralContainers().stream().anyMatch(c -> unsupported(c.getResources()))
                || spec.getContainers().stream().anyMatch(c -> hasClaims(c.getResources()))
                || spec.getInitContainers().stream().anyMatch(c -> hasClaims(c.getResources())))
            throw new IllegalArgumentException("受管 GPU 命名空间无法按整卡资源键计量 DRA、Pod 级或临时容器的设备请求");
        var quantities = GpuPodInventory.requests(pod);
        quantities.keySet().removeIf(key -> !key.equals(recordedKey) && otherKeys.contains(key));
        if (quantities.isEmpty()) return null;
        if (quantities.size() != 1) throw new IllegalArgumentException("单个 Pod 不能用多个设备键混合申请整卡");
        var entry = quantities.entrySet().iterator().next();
        String key = entry.getKey();
        long count = entry.getValue();
        if (count <= 0 || count > Integer.MAX_VALUE) throw new IllegalArgumentException("GPU 请求必须是正整数张数");
        if (!key.equals(recordedKey) && !gpuKeys.contains(key)) throw new IllegalArgumentException("未登记的扩展资源键：" + key);
        var all = new ArrayList<>(spec.getContainers());
        all.addAll(spec.getInitContainers());
        for (var c : all) {
            if (c.getResources() == null) continue;
            var req = c.getResources().getRequests().get(key);
            var limit = c.getResources().getLimits().get(key);
            if (req != null || limit != null) {
                if (limit == null || limit.getNumericalAmount().intValueExact() <= 0
                        || req != null && limit.getNumericalAmount().compareTo(req.getNumericalAmount()) != 0)
                    throw new IllegalArgumentException("容器 " + c.getName() + " 的 GPU limit 必须为正整数，显式 request 必须与之相等");
            }
        }
        return new DeviceRequest(key,count);
    }

    private Map<String,Long> classifyRequests(Pod pod, boolean existing, String bindingTarget) {
        var request = deviceRequest(pod,null);
        if (request == null) return Map.of();
        String key = request.key();
        long count = request.count();
        var spec = pod.getSpec();
        if (!existing && spec.getNodeName() != null && !spec.getNodeName().isBlank())
            throw new IllegalArgumentException("禁止通过 nodeName 直接绑定 GPU Pod");
        if (spec.getSchedulerName() != null && !spec.getSchedulerName().isBlank()
                && !"default-scheduler".equals(spec.getSchedulerName())) throw new IllegalArgumentException("GPU Pod 只能使用默认调度器");
        String id = pod.getMetadata() == null ? null : pod.getMetadata().getLabels().get(SPEC_LABEL);
        if (id == null && !GENERIC.equals(key)) {
            id = keys.entrySet().stream().filter(e -> key.equals(e.getValue())).map(Map.Entry::getKey).findFirst().orElse(null);
        }
        if (id == null || !key.equals(keys.get(id))) throw new IllegalArgumentException("缺少 GPU 规格标识或资源键与规格冲突：" + key);
        var group = supplies.get(id);
        var selector = spec.getNodeSelector();
        var affinity = spec.getAffinity() == null ? null : spec.getAffinity().getNodeAffinity();
        var required = affinity == null ? null : affinity.getRequiredDuringSchedulingIgnoredDuringExecution();
        if (GENERIC.equals(key)) {
            if (required == null || required.getNodeSelectorTerms().isEmpty()) requireConstraint(group,selector,null);
            else for (var term : required.getNodeSelectorTerms()) requireConstraint(group,selector,term);
        } else if (group.stream().noneMatch(s -> compatible(s.selector(),selector,required))) {
            throw new IllegalArgumentException("Pod 硬约束与独立资源键的整卡规格冲突：" + id);
        }
        String target = bindingTarget == null ? spec.getNodeName() : bindingTarget;
        if (target != null && !target.isBlank() && group.stream().noneMatch(s -> target.equals(s.node().getName())
                && includes(s.node().getLabels(),selector)
                && (required == null || required.getNodeSelectorTerms().stream().anyMatch(term -> matches(s.node(),term))))) {
            throw new IllegalArgumentException("目标节点或 Pod 硬调度约束与整卡规格冲突：" + id);
        }
        return Map.of(id,count);
    }

    private boolean unsupported(ResourceRequirements resources) {
        if (resources == null) return false;
        return hasClaims(resources) || resources.getLimits().keySet().stream().anyMatch(this::unclassifiedDevice)
                || resources.getRequests().keySet().stream().anyMatch(this::unclassifiedDevice);
    }

    private boolean unclassifiedDevice(String key) {
        return key.contains("/") && !otherKeys.contains(key);
    }

    private static boolean hasClaims(ResourceRequirements resources) {
        return resources != null && !resources.getClaims().isEmpty();
    }

    // Same structural check as the native admission guard. A missing non-SKU placement
    // label can be added later without changing the approved device type.
    private static boolean compatible(Map<String,String> pool,Map<String,String> selector,NodeSelector required) {
        if (selector.entrySet().stream().anyMatch(e -> pool.containsKey(e.getKey()) && !pool.get(e.getKey()).equals(e.getValue())))
            return false;
        return required == null || required.getNodeSelectorTerms().stream().anyMatch(term ->
                term.getMatchExpressions().stream().allMatch(e -> !pool.containsKey(e.getKey()) || matches(pool.get(e.getKey()),e)));
    }

    private static void requireConstraint(List<Supply> group, Map<String,String> selector, NodeSelectorTerm term) {
        var fixed = new HashMap<>(selector);
        if (term != null) for (var exp : term.getMatchExpressions()) {
            if ("In".equals(exp.getOperator()) && exp.getValues().size() == 1) {
                String value = exp.getValues().getFirst();
                String existing = fixed.putIfAbsent(exp.getKey(),value);
                if (existing != null && !existing.equals(value)) throw new IllegalArgumentException("GPU 节点选择条件相互冲突");
            }
        }
        if (group.stream().noneMatch(s -> includes(fixed,s.selector())))
            throw new IllegalArgumentException("通用 GPU 资源键需要能唯一确定整卡规格的 nodeSelector 或 required nodeAffinity");
    }

    static boolean matches(NodeDTO node, NodeSelectorTerm term) {
        if (term.getMatchExpressions().isEmpty() && term.getMatchFields().isEmpty()) return false;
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
