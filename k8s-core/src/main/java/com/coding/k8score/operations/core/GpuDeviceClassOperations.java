package com.coding.k8score.operations.core;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.GpuDeviceClass.*;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaList;
import java.util.regex.Pattern;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.util.regex.Matcher;

import java.util.*;

/** 复用本轮节点清单。每个集群只列一次类别、一次配额，按资源键关联。 */
public final class GpuDeviceClassOperations {
    private static final String REQUEST = "requests." + DraInventory.PREFIX;

    private GpuDeviceClassOperations() {}

    /**
     * 结合节点整卡供给、实际设备类和配额引用生成设备类清单。
     *
     * @param client 访问目标集群的客户端
     * @param nodes 用于汇总当前整卡供给和规格的节点清单
     */
    public static Inventory inventory(KubernetesClient client, List<NodeDTO> nodes) {
        return inventory(client, nodes, true);
    }

    /**
     * 结合节点和设备切片观测结果形成设备清单。
     *
     * @param client 访问目标集群的客户端
     */
    static Inventory inventory(KubernetesClient client, List<NodeDTO> nodes, boolean complete) {
        // 从节点整卡资源建立当前供给目录，后面用它核对设备类的选择条件。
        GpuQuotaRules rules = GpuQuotaRules.from(nodes);
        // 读取实际设备类，列表不可读时保留未知状态，不能据此认定缺失。
        Map<String, GenericKubernetesResource> actual = DraInventory.readClasses(client);
        // 合并当前供给和平台管理的历史规格，设备暂时消失后仍能查看原设备类。
        TreeSet<String> ids = new TreeSet<>(rules.ids());
        if (actual != null) {
            actual.forEach((id, item) -> {
                if (DraInventory.managed(item)) {
                    ids.add(id);
                }
            });
        }
        // 批量收集各规格的配额引用，读取失败和确实没有引用需要分开表示。
        Map<String, List<GpuDeviceClass.Quota>> quotas =
                ids.isEmpty() ? Map.<String, List<Quota>>of() : quotas(client, ids);
        TreeMap<String, GpuDeviceClass.Summary> classes = new TreeMap<String, Summary>();
        for (String id : ids) {
            List<GpuDeviceClass.Quota> refs = quotas == null ? List.<Quota>of() : quotas.getOrDefault(id, List.of());
            if (rules.ids().contains(id)) {
                // 使用当前供给生成的规格核对线上设备类，配额可读性另行记录。
                classes.put(id, new Summary(DraInventory.classState(actual, id, rules.requireSpec(id)), quotas != null, refs));
            } else {
                // 没有当前供给时从历史对象还原规格，切片清单不完整时保留供给未知状态。
                NodeGpuDTO.Resource spec = historicalSpec(actual.get(id));
                classes.put(id, spec == null ? new Summary("CLASS_CONFLICT", quotas != null, refs)
                        : new Summary(complete ? "NO_DEVICES" : "SUPPLY_UNKNOWN", quotas != null, refs,
                                spec.getProduct(), spec.getNominalGb()));
            }
        }
        return new Inventory(nodes, classes, actual != null);
    }

    // 旧版平台对象没有另存型号和显存。仅提取候选值，再用同一生成器逐项核对完整 spec 与名称。
    private static final Pattern PRODUCT = Pattern.compile("productName == '([A-Za-z0-9][A-Za-z0-9 ._+()/:-]{0,126})'");
    private static final Pattern MEMORY = Pattern.compile("quantity[(]'([1-9][0-9]{0,9})Gi'[)][)] <= 0$");
    static NodeGpuDTO.Resource historicalSpec(GenericKubernetesResource actual) {
        // 只识别平台管理且选择器结构符合预期的设备类，不从其他对象推断平台规格。
        if (!DraInventory.managed(actual) || !actual.getMetadata().getOwnerReferences().isEmpty()
                || !(actual.get("spec", "selectors") instanceof List<?> selectors)
                || selectors.size() != 1 || !(selectors.getFirst() instanceof Map<?, ?> selector)
                || !(selector.get("cel") instanceof Map<?, ?> cel) || !(cel.get("expression") instanceof String expr)) {
            return null;
        }
        Matcher product = PRODUCT.matcher(expr);
        Matcher memory = MEMORY.matcher(expr);
        if (!product.find() || !memory.find()) {
            return null;
        }
        NodeGpuDTO.Resource spec = new NodeGpuDTO.Resource();
        spec.setProduct(product.group(1));
        spec.setNominalGb(Long.parseLong(memory.group(1)));
        spec.setDriver(DraInventory.NVIDIA);
        if (!DraInventory.specId(spec.getProduct(), spec.getNominalGb()).equals(actual.getMetadata().getName())) {
            return null;
        }
        return DraInventory.matchesClass(actual, spec) ? spec : null;
    }

    static void validateId(String id) {
        if (id == null || !id.matches("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?")) {
            throw new BusinessValidationException("无效的 DeviceClass 名称");
        }
    }

    /** 外部配额也可能限制同一规格，分开列出，不能把多份上限相加。 */
    private static Map<String, List<Quota>> quotas(KubernetesClient client, Set<String> ids) {
        HashMap<String, List<GpuDeviceClass.Quota>> bySpec = new HashMap<String, List<Quota>>();
        try {
            ResourceQuotaList list = client.resourceQuotas().inAnyNamespace().list();
            // 后续判断依赖完整列表，不能把分页中的缺项当作资源不存在。
            if (list == null || list.getItems() == null || list.getMetadata() != null
                    && list.getMetadata().getContinue() != null && !list.getMetadata().getContinue().isBlank()) {
                return null;
            }
            for (ResourceQuota quota : list.getItems()) {
                // 只统计仍生效的配额，按当前请求中的 GPU 规格收集用量。
                collectQuota(quota, ids, bySpec);
            }
            bySpec.values().forEach(rows -> rows.sort(Comparator.comparing(Quota::namespace).thenComparing(Quota::name)));
            return bySpec;
        } catch (KubernetesClientException e) {
            return null;
        }
    }

    /** 一份配额可能限制多个规格，按各自的资源键读取上限和使用量。 */
    private static void collectQuota(ResourceQuota quota, Set<String> ids, Map<String, List<Quota>> bySpec) {
        ObjectMeta meta = quota.getMetadata();
        if (meta == null || meta.getDeletionTimestamp() != null || quota.getSpec() == null) {
            return;
        }
        for (Map.Entry<String, Quantity> entry : quota.getSpec().getHard().entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith(REQUEST)) {
                continue;
            }
            String id = key.substring(REQUEST.length());
            if (!ids.contains(id)) {
                continue;
            }
            Quantity used = quota.getStatus() == null ? null : quota.getStatus().getUsed().get(key);
            bySpec.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Quota(meta.getNamespace(),
                    meta.getName(), GpuNativeQuota.isDedicated(quota), cards(entry.getValue()), cards(used)));
        }
    }

    private static Long cards(Quantity amount) {
        if (amount == null) {
            return null;
        }
        try {
            return amount.getNumericalAmount().longValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    /**
     * 读取指定设备类的详细信息。
     *
     * @param client 访问目标集群的客户端
     * @param rules 从当前节点供给生成的规格规则，用于比对设备类选择器
     * @param id 用作 DeviceClass 名称的目标 GPU 规格标识
     */
    public static Detail detail(KubernetesClient client, GpuQuotaRules rules, String id) {
        validateId(id);
        GenericKubernetesResource actual =
                client.genericKubernetesResources(DraInventory.api("DeviceClass", "deviceclasses")).withName(id).get();
        // 已不在当前供给中的规格，只允许查看仍由平台管理的设备类。
        boolean supplied = rules.ids().contains(id);
        if (!supplied && !DraInventory.managed(actual)) {
            throw new IllegalArgumentException("该规格已不存在或不属于平台，请刷新目录");
        }
        if (actual != null) {
            actual.getMetadata().setManagedFields(null);
        }
        // 当前规格取自节点供给，历史规格必须能由设备类选择器反向核实。
        NodeGpuDTO.Resource spec = supplied ? rules.requireSpec(id) : historicalSpec(actual);
        if (spec == null) {
            return new Detail(id, "CLASS_CONFLICT", null, Serialization.asYaml(actual), null);
        }
        String state = !supplied ? (rules.supplyKnown() ? "NO_DEVICES" : "SUPPLY_UNKNOWN") : actual == null ? "CLASS_MISSING" :
                DraInventory.matchesClass(actual, spec) ? "READY" : "CLASS_CONFLICT";
        return new Detail(id, state, DraInventory.expression(spec),
                actual == null ? null : Serialization.asYaml(actual), Serialization.asYaml(DraInventory.desiredClass(id, spec)));
    }
}
