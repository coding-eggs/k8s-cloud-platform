package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.*;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8score.operations.core.GpuScheduling;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.RequiredArgsConstructor;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class WorkloadGpuService {
    private final KubernetesClientFactory clients;
    private final GpuQuotaManagement quotas;
    private final GpuValidationWorker validations;
    private final TenantSchedulingGuard scheduling;

    private record Snapshot(String at, List<NodeDTO> nodes, GpuQuotaRules rules) {}
    private static Snapshot snapshot(KubernetesClient client) {
        var at = Instant.now().toString();
        var list = client.nodes().list();
        if (list == null || list.getItems() == null || list.getMetadata() == null || !hasText(list.getMetadata().getResourceVersion())
                || hasText(list.getMetadata().getContinue()))
            throw new IllegalStateException("节点快照不完整，请刷新");
        var nodes = list.getItems().stream().map(new CoreV1NodeConverter()::revert).toList();
        return new Snapshot(at,nodes,GpuQuotaRules.from(nodes));
    }
    private static boolean hasText(String s) { return s != null && !s.isBlank(); }

    public GpuWorkloadOptions options(String cluster,String ns) {
        var observation = snapshot(clients.getAdminClient(cluster));
        var view = quotas.read(new GpuNamespaceQuota.Query(cluster,ns),observation.rules());
        var approved = view.rows().stream().filter(r -> approved(view,r)).toList();
        if (approved.isEmpty()) return new GpuWorkloadOptions(view.state(),List.of());
        List<GpuValidationView> evidence;
        try {
            evidence = validations.list(cluster,null);
        } catch (RuntimeException unavailable) {
            evidence = List.of();
        }
        var rows = new ArrayList<GpuWorkloadOptions.Row>();
        for (var row : approved) {
            var eligibleNodes = observation.nodes.stream().filter(n -> observation.rules.supplies(row.specId(),n))
                    .map(NodeDTO::getName).collect(java.util.stream.Collectors.toSet());
            var groups = evidence.stream().filter(g -> row.specId().equals(g.getSpecId()) && g.getNodes() != null
                    && g.getNodes().stream().anyMatch(eligibleNodes::contains)).toList();
            var statuses = groups.stream().map(GpuValidationView::getStatus).filter(Objects::nonNull).distinct().sorted().toList();
            var official = groups.stream().map(GpuValidationView::getOfficialStatus).filter(Objects::nonNull).distinct().sorted().toList();
            rows.add(new GpuWorkloadOptions.Row(row.specId(),observation.rules().product(row.specId()),
                    observation.rules().nominalGb(row.specId()),row.resourceKey(),row.mode(),row.hard(),row.used(),row.remaining(),
                    row.selectors(),statuses.isEmpty() ? List.of("UNKNOWN") : statuses,official.isEmpty() ? List.of("UNKNOWN") : official));
        }
        return new GpuWorkloadOptions(view.state(),rows);
    }

    private static boolean approved(GpuNamespaceQuota.View view,GpuNamespaceQuota.Row row) {
        return "EFFECTIVE".equals(view.state()) && row.hard() != null && row.hard() > 0
                && Set.of("ADMISSION","NATIVE_KEY").contains(row.mode()) && !row.selectors().isEmpty();
    }

    private static Pod pod(WorkloadDTO body) {
        var template = new WorkloadConverter().buildTemplate(body);
        return new PodBuilder().withMetadata(template.getMetadata()).withSpec(template.getSpec()).build();
    }

    private static List<Container> containers(Pod pod) {
        return Stream.concat(pod.getSpec().getContainers().stream(),pod.getSpec().getInitContainers().stream()).toList();
    }

    private static Set<String> deviceKeys(Pod pod) {
        var keys = new TreeSet<String>();
        for (var c : containers(pod)) {
            if (c.getResources() == null) continue;
            Stream.concat(c.getResources().getRequests().entrySet().stream(),c.getResources().getLimits().entrySet().stream())
                    .filter(e -> e.getKey().contains("/") && e.getValue().getNumericalAmount().signum() != 0)
                    .forEach(e -> keys.add(e.getKey()));
        }
        return keys;
    }

    public void validate(WorkloadDTO body,String cluster) {
        if (body.getPodTemplate() == null) return;
        var pod = pod(body);
        var id = pod.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
        var devices = deviceKeys(pod);
        if (id == null && devices.isEmpty()) return;
        var observation = snapshot(clients.getAdminClient(cluster));
        if (id == null && !requiresSelection(devices,observation,pod)) return;
        var view = quotas.read(new GpuNamespaceQuota.Query(cluster,body.getNamespace()),observation.rules);
        var selection = selection(observation,view,pod);
        String binding = GpuScheduling.directBindingError(observation.nodes,observation.rules,selection.specId(),pod.getSpec().getNodeName());
        if (binding != null) throw new IllegalArgumentException(binding);
        long amount = GpuScheduling.requests(pod).get(selection.resourceKey());
        if (amount > selection.hard()) throw new IllegalArgumentException("所选 GPU 规格的每副本申请超过获批上限：" + selection.specId());
    }

    private static boolean requiresSelection(Set<String> devices,Snapshot observation,Pod pod) {
        var spec = pod.getSpec();
        var keys = new HashSet<String>();
        observation.nodes.stream().map(NodeDTO::getGpu).filter(Objects::nonNull)
                .forEach(gpu -> keys.addAll(gpu.getResources().keySet()));
        var gpuKeys = devices.stream().filter(k -> keys.contains(k) || k.startsWith("nvidia.com/")).toList();
        if (gpuKeys.isEmpty()) return false;
        var placementNodes = observation.nodes;
        if (hasText(spec.getNodeName())) {
            var target = observation.nodes.stream().filter(n -> n.getName().equals(spec.getNodeName())).findFirst().orElse(null);
            if (target == null || target.getGpu() == null || !target.getGpu().getResources().keySet().containsAll(gpuKeys)
                    || !GpuScheduling.matchesPlacement(target,spec))
                throw new IllegalArgumentException("无法核实指定节点的 GPU 和硬约束，请清除 nodeName 并使用调度器");
            placementNodes = List.of(target);
        }
        for (var key : gpuKeys) {
            if (key.equals("nvidia.com/gpu.shared") || key.startsWith("nvidia.com/mig-")) continue;
            var reachable = placementNodes.stream().filter(n -> n.getGpu() != null && n.getGpu().getResources().containsKey(key)
                    && GpuScheduling.matchesPlacement(n,spec)).toList();
            if (reachable.isEmpty() || reachable.stream().anyMatch(n -> !Set.of("MIG","VGPU","TIME_SLICING","MPS","SHARED")
                    .contains(n.getGpu().getMode()))) return true;
        }
        return false;
    }

    private static GpuNamespaceQuota.Row selection(Snapshot observation,GpuNamespaceQuota.View view,Pod pod) {
        String id = pod.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
        // Validate immutable SKU/key and all OR branches. Current free capacity and custom
        // scheduling preferences never become admission requirements.
        if (!hasText(id)) throw new IllegalArgumentException("请选择本命名空间已获批的整卡规格；整卡池须具备独立标签");
        var row = view.rows().stream().filter(r -> id.equals(r.specId()) && approved(view,r)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("规格未获批、生效状态未知或整卡节点池缺少可区分的标签：" + id));
        for (var c : containers(pod)) {
            var resources = c.getResources();
            if (resources == null) continue;
            var key = row.resourceKey();
            var req = resources.getRequests().get(key);
            var lim = resources.getLimits().get(key);
            if (req == null && lim == null) continue;
            try {
                if (lim == null || lim.getNumericalAmount().intValueExact() < 1 ||
                        req != null && req.getNumericalAmount().compareTo(lim.getNumericalAmount()) != 0)
                    throw new ArithmeticException();
            } catch (ArithmeticException invalid) {
                throw new IllegalArgumentException("容器 " + c.getName() + " 的 " + key + " 需要正整数 limit，显式 request 须与其相等");
            }
        }
        var unbound = new PodBuilder(pod).editSpec().withNodeName(null).endSpec().build();
        if (!observation.rules.classify(unbound).containsKey(id)) throw new IllegalArgumentException("所选规格缺少 GPU 请求：" + id);
        return row;
    }

    public GpuSchedulingPreview preview(WorkloadDTO body) {
        var client = clients.getAdminClient(body.getClusterId());
        var observation = snapshot(client);
        var view = quotas.read(new GpuNamespaceQuota.Query(body.getClusterId(),body.getNamespace()),observation.rules);
        var pod = pod(body);
        scheduling.enforce(body.getClusterId(), pod.getSpec());
        var row = selection(observation,view,pod);
        Map<String,Map<String,Long>> used = null;
        try {
            var all = client.pods().inAnyNamespace().list();
            if (all != null && all.getItems() != null && all.getMetadata() != null && hasText(all.getMetadata().getResourceVersion())
                    && !hasText(all.getMetadata().getContinue())) used = GpuScheduling.allocated(all.getItems());
        } catch (KubernetesClientException | ArithmeticException unavailable) {
            // Unknown usage is explicitly excluded, never interpreted as zero allocated cards.
        }
        var result = GpuScheduling.preview(observation.at,observation.nodes,used,observation.rules,pod,row.specId(),row.resourceKey());
        var notes = new ArrayList<>(result.notes());
        if (row.remaining() == null) notes.add("当前命名空间该规格的剩余额度未知。");
        else if (result.perPod() > row.remaining()) notes.add("该 GPU 规格剩余额度不足，新的 Pod 可能因配额被拒绝。");
        return new GpuSchedulingPreview(result.observedAt(),result.candidates(),result.matched(),result.maxFree(),result.excluded(),result.perPod(),result.directBindingError(),notes);
    }
}
