package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuDeviceClass.*;
import com.coding.common.models.k8s.dto.NodeDTO;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;

import java.util.*;

/** 复用本轮节点清单。每个有卡集群只列一次类别、一次配额，按资源键关联。 */
public final class GpuDeviceClassOperations {
    private static final String REQUEST = "requests." + DraInventory.PREFIX;

    private GpuDeviceClassOperations() {}

    public static Inventory inventory(KubernetesClient client, List<NodeDTO> nodes) {
        var rules = GpuQuotaRules.from(nodes);
        if (rules.ids().isEmpty()) return new Inventory(nodes, Map.of());
        var issues = rules.classIssues(client);
        var quotas = quotas(client, rules.ids());
        var classes = new TreeMap<String, Summary>();
        for (String id : rules.ids()) {
            classes.put(id, new Summary(issues.getOrDefault(id, "READY"), quotas != null,
                    quotas == null ? List.of() : quotas.getOrDefault(id, List.of())));
        }
        return new Inventory(nodes, classes);
    }

    /** 外部配额也可能限制同一规格，分开列出，不能把多份上限相加。 */
    private static Map<String, List<Quota>> quotas(KubernetesClient client, Set<String> ids) {
        var bySpec = new HashMap<String, List<Quota>>();
        try {
            var list = client.resourceQuotas().inAnyNamespace().list();
            if (list == null || list.getItems() == null || list.getMetadata() != null
                    && list.getMetadata().getContinue() != null && !list.getMetadata().getContinue().isBlank()) return null;
            for (var quota : list.getItems()) {
                var meta = quota.getMetadata();
                if (meta == null || meta.getDeletionTimestamp() != null || quota.getSpec() == null) continue;
                for (var entry : quota.getSpec().getHard().entrySet()) {
                    String key = entry.getKey();
                    if (!key.startsWith(REQUEST)) continue;
                    String id = key.substring(REQUEST.length());
                    if (!ids.contains(id)) continue;
                    var used = quota.getStatus() == null ? null : quota.getStatus().getUsed().get(key);
                    bySpec.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Quota(meta.getNamespace(),
                            meta.getName(), GpuNativeQuota.isDedicated(quota), cards(entry.getValue()), cards(used)));
                }
            }
            bySpec.values().forEach(rows -> rows.sort(Comparator.comparing(Quota::namespace).thenComparing(Quota::name)));
            return bySpec;
        } catch (KubernetesClientException e) {
            return null;
        }
    }

    private static Long cards(Quantity amount) {
        if (amount == null) return null;
        try {
            return amount.getNumericalAmount().longValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    public static Detail detail(KubernetesClient client, GpuQuotaRules rules, String id) {
        var spec = rules.requireSpec(id);
        var actual = client.genericKubernetesResources(DraInventory.api("DeviceClass", "deviceclasses")).withName(id).get();
        if (actual != null) actual.getMetadata().setManagedFields(null);
        String state = actual == null ? "CLASS_MISSING" :
                DraInventory.matchesClass(actual, spec) ? "READY" : "CLASS_CONFLICT";
        return new Detail(id, state, DraInventory.expression(spec),
                actual == null ? null : Serialization.asYaml(actual), Serialization.asYaml(DraInventory.desiredClass(id, spec)));
    }
}
