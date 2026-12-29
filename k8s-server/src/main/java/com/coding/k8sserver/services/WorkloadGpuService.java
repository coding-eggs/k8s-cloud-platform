package com.coding.k8sserver.services;

import com.coding.common.exception.BusinessValidationException;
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
        // 由管理端读取集群节点和 GPU 供给快照，同一快照可在短时间内复用。
        GpuReadSnapshots.Snapshot observation = snapshots.catalog(cluster,clients.getAdminClient(cluster));
        // 使用快照中的供给规则读取目标空间的实际配额，避免重复盘点节点。
        GpuNamespaceQuota.View view = quotas.read(new GpuNamespaceQuota.Query(cluster,ns),observation.rules());
        // 只展示配额已生效、上限为正且模式为 DRA 的规格。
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
            // 验收信息取近期快照，读取失败时标记为未知，不移除已获批规格。
            evidence = validations.recent(cluster);
        } catch (RuntimeException unavailable) {
            evidence = List.of();
        }
        ArrayList<GpuWorkloadOptions.Row> rows = new ArrayList<GpuWorkloadOptions.Row>();
        for (GpuNamespaceQuota.Row row : approved) {
            // 先按规格找出能供卡的节点，再筛选覆盖这些节点的验收记录。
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
        // 将请求模板转换为单个 Pod 计算用量，DaemonSet 校验按一个副本计。
        validateTarget(cluster, body.getNamespace(), pod(body), replicas, null, null);
    }

    /** 完整编辑、行内镜像更新和回滚均在最终模板写入前调用。 */
    public void validateUpdate(String cluster, HasMetadata old, HasMetadata next) {
        String namespace = next.getMetadata().getNamespace();
        if (next instanceof Deployment d) {
            // Deployment 同时传入新旧对象，供后续判断滚动更新是否需要额外卡数。
            validateTarget(cluster, namespace, pod(d.getSpec().getTemplate()), d.getSpec().getReplicas(),
                    (Deployment) old, d);
        } else if (next instanceof StatefulSet sts) {
            // StatefulSet 按目标副本数核对总需求，不进入 Deployment 的新旧副本重叠检查。
            validateTarget(cluster, namespace, pod(sts.getSpec().getTemplate()), sts.getSpec().getReplicas(), null, null);
        } else if (next instanceof DaemonSet ds) {
            // DaemonSet 校验单个 Pod 的需求，不用集群节点总数放大申请量。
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
        // 正式写入前重新读取节点与设备供给，不沿用预览阶段缓存的结论。
        GpuReadSnapshots.Snapshot observation = GpuReadSnapshots.fresh(clients.getAdminClient(cluster));

        // 用刚读取的供给规则检查目标空间当前配额的生效状态。
        GpuNamespaceQuota.View view = quotas.read(new GpuNamespaceQuota.Query(cluster,namespace),observation.rules());
        // 按模板的规格标签匹配额度，核对容器实际请求的资源键和卡数。
        GpuNamespaceQuota.Row selection = selection(view,pod);
        // 直接绑定节点时，结合本次节点快照确认目标能否提供所选规格。
        String binding = GpuScheduling.directBindingError(observation.nodes(),observation.rules(),selection.specId(),pod.getSpec().getNodeName());
        if (binding != null) {
            throw new BusinessValidationException(binding);
        }
        long amount = GpuScheduling.requests(pod).get(selection.resourceKey());
        int replicas = Objects.requireNonNullElse(requested, 1);
        // 按单个 Pod 用量和目标副本数估算稳定运行所需卡数，与额度上限比较。
        long demand = Math.multiplyExact(amount, replicas);
        if (demand > selection.hard()) {
            throw new BusinessValidationException("GPU 规格 " + selection.specId() + " 的配额上限为 " + selection.hard()
                    + " 张，" + replicas + " 个副本共需 " + demand + " 张。请减少副本数或每个副本的 GPU 张数。");
        }
        // 只有原副本数不变、全部可用且更新策略要求先增副本的 Deployment 才继续检查。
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
        // 按同一资源键计算旧模板每个 Pod 的占用，原先没有用卡时跳过重叠检查。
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
        // 核对额外启动一个新副本时的剩余配额和集群总供给。
        GpuRollout.checkOverlap(next.getMetadata().getName(), selection, oldAmount, amount, replicas);
    }

    private static boolean gpuKey(String key) {
        return key.startsWith(GpuNamespaceQuota.RESOURCE_PREFIX) || key.startsWith("nvidia.com/");
    }

    /** 解析工作负载选择的设备规格。 */
    private static GpuNamespaceQuota.Row selection(GpuNamespaceQuota.View view,Pod pod) {
        String id = pod.getMetadata() == null ? null : pod.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
        if (!hasText(id)) {
            throw new BusinessValidationException("请选择本命名空间已获批的整卡规格");
        }
        GpuNamespaceQuota.Row row = view.rows().stream().filter(r -> id.equals(r.specId()) && approved(view,r)).findFirst()
                .orElseThrow(() -> new BusinessValidationException("此 GPU 规格的配额未获批、尚未生效，或暂无节点提供该规格：" + id));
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
                throw new BusinessValidationException("容器 " + c.getName() + " 的 GPU 张数必须是正整数。"
                        + "如果同时填写了请求和上限，两者必须相同。资源名为 " + key + "。");
            }
        }
        // 汇总普通容器与初始化容器的 GPU 资源键，不能混用其他规格。
        if (!deviceKeys(pod).equals(Set.of(row.resourceKey()))) {
            throw new BusinessValidationException("容器 GPU 请求与已批准的 DRA 规格不一致 " + id);
        }
        return row;
    }

    /** 预览工作负载的 GPU 调度结果。 */
    public GpuSchedulingPreview preview(WorkloadDTO body) {
        // 集群级节点与占用量由管理端读取，申请范围仍取工作负载所在的命名空间。
        KubernetesClient client = clients.getAdminClient(body.getClusterId());
        // 节点和供给规则取自同一份目录快照，观测时间会随预览结果返回。
        GpuReadSnapshots.Snapshot observation = snapshots.catalog(body.getClusterId(),client);
        // 复用这份供给规则读取目标空间的配额，避免候选规格和节点判断使用不同的盘点结果。
        GpuNamespaceQuota.View view =
                quotas.read(new GpuNamespaceQuota.Query(body.getClusterId(),body.getNamespace()),observation.rules());
        // 按实际工作负载模板构建待评估的 Pod，不在集群中创建对象。
        Pod pod = pod(body);
        // 先执行当前身份对应的调度限制，预览同样检查控制面容忍和节点直绑。
        scheduling.enforce(body.getClusterId(), pod.getSpec());
        // 按有效配额选出对应规格，再核对模板的 GPU 资源键及每个容器的卡数格式。
        GpuNamespaceQuota.Row row = selection(view,pod);
        // 单独读取节点已分配量，无法确认占用时保留未知状态。
        Map<String, Map<String, Long>> used = snapshots.allocated(body.getClusterId(),client);
        // 用节点条件、规格供给和已分配量估算单个 Pod 的可选节点与空闲卡数。
        GpuSchedulingPreview result =
                GpuScheduling.preview(observation.at(),observation.nodes(),used,observation.rules(),pod,row.specId(),row.resourceKey());
        ArrayList<String> notes = new ArrayList<>(result.notes());
        // 剩余额度只用来补充提示，未知或不足时保留已经算出的节点结果。
        if (row.remaining() == null) {
            notes.add("当前命名空间该规格的剩余额度未知。");
        }
        else if (result.perPod() > row.remaining()) {
            notes.add("此规格的剩余额度不足，可能无法创建新的 Pod。");
        }
        return new GpuSchedulingPreview(result.observedAt(),result.candidates(),result.matched(),result.maxFree(),result.excluded(),result.perPod(),result.directBindingError(),notes);
    }
}
