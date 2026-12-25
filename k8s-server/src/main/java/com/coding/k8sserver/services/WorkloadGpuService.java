package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.*;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8score.operations.core.GpuScheduling;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/** 提供工作负载的 GPU 选项，校验创建与更新请求并生成预览。 */
@Service
@RequiredArgsConstructor
public class WorkloadGpuService {
    private final KubernetesClientFactory clients;
    private final GpuQuotaManagement quotas;
    private final GpuValidationWorker validations;
    private final TenantSchedulingGuard scheduling;

    private final GpuReadSnapshots snapshots;
    private static boolean hasText(String s) { return s != null && !s.isBlank(); }

    /** 获取工作负载可选的 GPU 配置。 */
    public GpuWorkloadOptions options(String cluster,String ns) {
        GpuReadSnapshots.Snapshot observation = snapshots.catalog(cluster,clients.getAdminClient(cluster));
        GpuNamespaceQuota.View view = quotas.read(new GpuNamespaceQuota.Query(cluster,ns),observation.rules());
        List<GpuNamespaceQuota.Row> approved = view.rows().stream().filter(r -> approved(view,r)).toList();
        ArrayList<String> warnings = new ArrayList<String>();
        for (GpuNamespaceQuota.Row row : view.rows()) {
            if (row.hard() == null || row.hard() <= 0 || "DRA".equals(row.mode())) {
                continue;
            }
            warnings.add(row.specId() + switch (row.mode()) {
                case "CLASS_MISSING" -> " 的 DeviceClass 缺失，请联系管理员修复";
                case "CLASS_CONFLICT" -> " 的 DeviceClass 归属或配置冲突，请联系管理员核对";
                case "UNAVAILABLE" -> " 已有配额，但暂无节点提供此规格。请检查节点和 DRA 驱动是否已上报设备";
                default -> " 的 DeviceClass 暂时无法核验，请刷新重试";
            });
        }
        if ("PENDING".equals(view.state())) {
            warnings.add("GPU 配额尚未生效，请稍后刷新");
        }
        else if (view.rows().isEmpty()) {
            warnings.add("未发现 GPU 整卡规格，请检查节点和 DRA 驱动是否已上报设备");
        }
        if (approved.isEmpty()) {
            return new GpuWorkloadOptions(view.state(),List.of(),warnings);
        }
        List<GpuValidationView> evidence;
        try {
            evidence = validations.recent(cluster);
        } catch (RuntimeException unavailable) {
            evidence = List.of();
        }
        ArrayList<GpuWorkloadOptions.Row> rows = new ArrayList<GpuWorkloadOptions.Row>();
        for (GpuNamespaceQuota.Row row : approved) {
            Set<String> eligibleNodes = observation.nodes().stream().filter(n -> observation.rules().supplies(row.specId(),n))
                    .map(NodeDTO::getName).collect(Collectors.toSet());
            List<GpuValidationView> groups = evidence.stream().filter(g -> row.specId().equals(g.getSpecId()) && g.getNodes() != null
                    && g.getNodes().stream().anyMatch(eligibleNodes::contains)).toList();
            List<String> statuses =
                    groups.stream().map(GpuValidationView::getStatus).filter(Objects::nonNull).distinct().sorted().toList();
            List<String> official =
                    groups.stream().map(GpuValidationView::getOfficialStatus).filter(Objects::nonNull).distinct().sorted().toList();
            rows.add(new GpuWorkloadOptions.Row(row.specId(),observation.rules().product(row.specId()),
                    observation.rules().nominalGb(row.specId()),row.resourceKey(),row.mode(),row.hard(),row.used(),row.remaining(),
                    statuses.isEmpty() ? List.of("UNKNOWN") : statuses,official.isEmpty() ? List.of("UNKNOWN") : official));
        }
        return new GpuWorkloadOptions(view.state(),rows,warnings);
    }

    private static boolean approved(GpuNamespaceQuota.View view,GpuNamespaceQuota.Row row) {
        return "EFFECTIVE".equals(view.state()) && row.hard() != null && row.hard() > 0
                && "DRA".equals(row.mode());
    }

    private static Pod pod(WorkloadDTO body) {
        return pod(new WorkloadConverter().buildTemplate(body));
    }

    private static Pod pod(PodTemplateSpec template) {
        return new PodBuilder().withMetadata(template.getMetadata()).withSpec(template.getSpec()).build();
    }

    private static List<Container> containers(Pod pod) {
        return Stream.concat(pod.getSpec().getContainers().stream(),pod.getSpec().getInitContainers().stream()).toList();
    }

    private static Set<String> deviceKeys(Pod pod) {
        TreeSet<String> keys = new TreeSet<String>();
        for (Container c : containers(pod)) {
            if (c.getResources() == null) {
                continue;
            }
            Stream.concat(c.getResources().getRequests().entrySet().stream(),c.getResources().getLimits().entrySet().stream())
                    .filter(e -> gpuKey(e.getKey()))
                    .forEach(e -> keys.add(e.getKey()));
        }
        return keys;
    }

    /** 校验工作负载的 GPU 请求。 */
    public void validate(WorkloadDTO body,String cluster) {
        if (body.getPodTemplate() == null) {
            return;
        }
        Integer replicas = body.getReplicas();
        if (WorkloadConverter.KIND_DAEMONSET.equals(body.getKind())) {
            replicas = 1;
        }
        validateTarget(cluster, body.getNamespace(), pod(body), replicas, null, null);
    }

    /** 完整编辑、行内镜像更新和回滚均在最终模板写入前调用。 */
    public void validateUpdate(String cluster, HasMetadata old, HasMetadata next) {
        String namespace = next.getMetadata().getNamespace();
        if (next instanceof Deployment d) {
            validateTarget(cluster, namespace, pod(d.getSpec().getTemplate()), d.getSpec().getReplicas(),
                    (Deployment) old, d);
        } else if (next instanceof StatefulSet sts) {
            validateTarget(cluster, namespace, pod(sts.getSpec().getTemplate()), sts.getSpec().getReplicas(), null, null);
        } else if (next instanceof DaemonSet ds) {
            validateTarget(cluster, namespace, pod(ds.getSpec().getTemplate()), 1, null, null);
        }
    }

    /**
     * 校验目标节点和设备是否符合工作负载要求。
     *
     * @param namespace 资源所属的命名空间
     */
    private void validateTarget(String cluster, String namespace, Pod pod, Integer requested,
                                Deployment old, Deployment next) {
        String id = pod.getMetadata() == null ? null : pod.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
        Set<String> devices = deviceKeys(pod);
        if (id == null && devices.isEmpty()) {
            return;
        }
        GpuReadSnapshots.Snapshot observation = GpuReadSnapshots.fresh(clients.getAdminClient(cluster));

        GpuNamespaceQuota.View view = quotas.read(new GpuNamespaceQuota.Query(cluster,namespace),observation.rules());
        GpuNamespaceQuota.Row selection = selection(view,pod);
        String binding = GpuScheduling.directBindingError(observation.nodes(),observation.rules(),selection.specId(),pod.getSpec().getNodeName());
        if (binding != null) {
            throw new IllegalArgumentException(binding);
        }
        long amount = GpuScheduling.requests(pod).get(selection.resourceKey());
        int replicas = Objects.requireNonNullElse(requested, 1);
        long demand = Math.multiplyExact(amount, replicas);
        if (demand > selection.hard()) {
            throw new IllegalArgumentException("GPU 规格 " + selection.specId() + " 的配额上限为 " + selection.hard()
                    + " 张，" + replicas + " 个副本共需 " + demand + " 张。请减少副本数或每个副本的 GPU 张数。");
        }
        if (old == null || old.getStatus() == null || old.getSpec() == null
                || !Objects.equals(old.getSpec().getReplicas(), replicas)
                || !Objects.equals(old.getStatus().getAvailableReplicas(), replicas)
                || !GpuRollout.needsExtraPod(next.getSpec().getStrategy(), replicas)) {
            return;
        }
        PodTemplateSpec prior = old.getSpec().getTemplate();
        if (prior == null || prior.getMetadata() == null
                || !id.equals(prior.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL))) {
            return;
        }
        long oldAmount = GpuScheduling.requests(pod(prior)).getOrDefault(selection.resourceKey(), 0L);
        if (oldAmount == 0) {
            return;
        }
        // 只比较平台可编辑的模板字段，忽略工作负载状态、版本和策略本身的变化。
        if (Objects.equals(prior, next.getSpec().getTemplate())) {
            return;
        }
        WorkloadConverter converter = new WorkloadConverter();
        if (oldAmount == amount && Objects.equals(converter.revert(old).getPodTemplate(),
                converter.revert(next).getPodTemplate())) {
            return;
        }
        GpuRollout.checkOverlap(next.getMetadata().getName(), selection, oldAmount, amount, replicas);
    }

    private static boolean gpuKey(String key) {
        return key.startsWith(GpuNamespaceQuota.RESOURCE_PREFIX) || key.startsWith("nvidia.com/");
    }

    /** 解析工作负载选择的设备规格。 */
    private static GpuNamespaceQuota.Row selection(GpuNamespaceQuota.View view,Pod pod) {
        String id = pod.getMetadata() == null ? null : pod.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
        if (!hasText(id)) {
            throw new IllegalArgumentException("请选择本命名空间已获批的整卡规格");
        }
        GpuNamespaceQuota.Row row = view.rows().stream().filter(r -> id.equals(r.specId()) && approved(view,r)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("此 GPU 规格的配额未获批、尚未生效，或暂无节点提供该规格：" + id));
        for (Container c : containers(pod)) {
            ResourceRequirements resources = c.getResources();
            if (resources == null) {
                continue;
            }
            String key = row.resourceKey();
            Quantity req = resources.getRequests().get(key);
            Quantity lim = resources.getLimits().get(key);
            if (req == null && lim == null) {
                continue;
            }
            try {
                if (lim == null || lim.getNumericalAmount().intValueExact() < 1 ||
                        req != null && req.getNumericalAmount().compareTo(lim.getNumericalAmount()) != 0) {
                    throw new ArithmeticException();
                }
            } catch (ArithmeticException invalid) {
                throw new IllegalArgumentException("容器 " + c.getName() + " 的 GPU 张数必须是正整数。如果同时填写了请求和上限，两者必须相同。资源名为 " + key + "。");
            }
        }
        if (!deviceKeys(pod).equals(Set.of(row.resourceKey()))) {
            throw new IllegalArgumentException("容器 GPU 请求与已批准的 DRA 规格不一致 " + id);
        }
        return row;
    }

    /** 预览工作负载的 GPU 调度结果。 */
    public GpuSchedulingPreview preview(WorkloadDTO body) {
        KubernetesClient client = clients.getAdminClient(body.getClusterId());
        GpuReadSnapshots.Snapshot observation = snapshots.catalog(body.getClusterId(),client);
        GpuNamespaceQuota.View view =
                quotas.read(new GpuNamespaceQuota.Query(body.getClusterId(),body.getNamespace()),observation.rules());
        Pod pod = pod(body);
        scheduling.enforce(body.getClusterId(), pod.getSpec());
        GpuNamespaceQuota.Row row = selection(view,pod);
        Map<String, Map<String, Long>> used = snapshots.allocated(body.getClusterId(),client);
        GpuSchedulingPreview result =
                GpuScheduling.preview(observation.at(),observation.nodes(),used,observation.rules(),pod,row.specId(),row.resourceKey());
        ArrayList<String> notes = new ArrayList<>(result.notes());
        if (row.remaining() == null) {
            notes.add("当前命名空间该规格的剩余额度未知。");
        }
        else if (result.perPod() > row.remaining()) {
            notes.add("此规格的剩余额度不足，可能无法创建新的 Pod。");
        }
        return new GpuSchedulingPreview(result.observedAt(),result.candidates(),result.matched(),result.maxFree(),result.excluded(),result.perPod(),result.directBindingError(),notes);
    }
}
