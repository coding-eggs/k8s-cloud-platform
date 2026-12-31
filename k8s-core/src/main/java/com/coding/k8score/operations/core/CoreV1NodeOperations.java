package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.NodeAddressDTO;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeDrainResultDTO;
import com.coding.common.models.k8s.dto.NodeEventDTO;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.converter.impl.core.NodeAddresses;
import com.coding.k8score.util.KubernetesRejection;
import com.coding.k8score.util.QuantityUtil;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.NodeSpec;
import io.fabric8.kubernetes.api.model.NodeStatus;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.Taint;
import io.fabric8.kubernetes.api.model.TaintBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.Eviction;
import io.fabric8.kubernetes.api.model.policy.v1.EvictionBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * core/v1 Node 操作（集群级）。节点无平台侧 create/delete；提供 cordon/uncordon、drain、标签+Taint 编辑、
 * 按节点 Pod 聚合、节点事件。所有 K8s 语义都收在这里，k8s-server 只做边界透传。
 */
@Slf4j
public class CoreV1NodeOperations {

    private static final String MISSING_POD_IDENTITY = "缺少 Pod 身份或版本，请刷新";
    private final KubernetesClient client;
    private final CommonConverter<Node, NodeDTO> converter;

    public CoreV1NodeOperations(KubernetesClient client, CommonConverter<Node, NodeDTO> converter) {
        this.client = client;
        this.converter = converter;
    }

    /**
     * 按查询条件列出 Node 资源。
     *
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    public List<NodeDTO> list(String labelSelector, String fieldSelector) {
        List<NodeDTO> nodes = readNodes(labelSelector, fieldSelector);
        // 在已有节点信息上补充设备切片，读取不完整时仍返回基础节点列表。
        DraInventory.populate(client, nodes);
        return nodes;
    }

    /** 读取节点与设备切片，并将切片读取是否完整传给设备清单构造逻辑。 */
    public GpuDeviceClass.Inventory gpuInventory() {
        // 设备目录需要全部节点，先获取节点基础信息并按需补查硬件特征。
        List<NodeDTO> nodes = readNodes(null, null);
        // 保留切片列表的读取结果，区分请求不完整和确实没有匹配设备。
        boolean complete = DraInventory.populate(client, nodes);
        // 结合节点供给、设备类和配额生成目录，切片读取不完整时历史规格的供给可能未知。
        return GpuDeviceClassOperations.inventory(client, nodes, complete);
    }

    private List<NodeDTO> readNodes(String labelSelector, String fieldSelector) {
        ListOptions o = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            o.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            o.setFieldSelector(fieldSelector);
        }
        // 空行没有节点身份，不能参与后续的硬件发现或切片匹配。
        List<NodeDTO> nodes = client.nodes().list(o).getItems().stream()
                .filter(Objects::nonNull).map(converter::revert).toList();
        // 仅对发现结果待确认且带相关特征标签的节点补查 NFD。
        NfdGpuDiscovery.complete(client, nodes);
        return nodes;
    }

    /**
     * 按名称读取 Node 资源。
     *
     * @param name 目标名称
     * @return 查得的资源信息
     */
    public NodeDTO get(String name) {
        requireName(name);
        NodeDTO node = converter.revert(client.nodes().withName(name).get());
        if (node != null) {
            NfdGpuDiscovery.complete(client, List.of(node));
            DraInventory.populateDetail(client, node);
        }
        return node;
    }

    /**
     * 节点地址窄投影（NodePort 直连用）：全部节点的 name + InternalIP/ExternalIP + Ready。
     * <p>与 {@link #list} 的区别是<b>刻意不回</b>容量/可分配量/标签/污点/Pod 数 —— 消费者是租户可达的
     * 工作负载列表页，只需要"哪台机器能连"。要完整节点信息走 list（平台侧）。
     */
    public List<NodeAddressDTO> addresses() {
        return projectAddresses(client.nodes().list().getItems());
    }

    /**
     * 仅提取租户直连所需的节点名、内外网 IP 和 Ready 标记。未上报状态的节点保留名称。
     *
     * @param nodes 集群节点列表
     * @return 按原顺序生成的节点地址列表
     */
    public List<NodeAddressDTO> projectAddresses(List<Node> nodes) {
        List<NodeAddressDTO> out = new ArrayList<>();
        if (nodes == null) {
            return out;
        }
        for (Node node : nodes) {
            if (node == null) {
                continue;
            }
            NodeAddressDTO dto = new NodeAddressDTO();
            dto.setName(node.getMetadata() == null ? null : node.getMetadata().getName());
            NodeStatus status = node.getStatus();
            // 只复用地址选择，不读取节点标签、容量、设备和 Pod 信息。
            if (status != null) {
                dto.setInternalIp(NodeAddresses.preferredIp(status.getAddresses(), "InternalIP"));
                dto.setExternalIp(NodeAddresses.preferredIp(status.getAddresses(), "ExternalIP"));
            }
            // 直连只在最后一条 Ready 的状态为 True 时标作就绪。
            dto.setReady(status != null && isReady(status.getConditions()));
            out.add(dto);
        }
        return out;
    }

    private boolean isReady(List<NodeCondition> conditions) {
        if (conditions == null) {
            return false;
        }
        boolean ready = false;
        for (NodeCondition condition : conditions) {
            if (condition != null && "Ready".equals(condition.getType())) {
                ready = "True".equals(condition.getStatus());
            }
        }
        return ready;
    }

    /**
     * 导出 YAML 格式的 Node 资源，序列化前移除 managedFields。
     *
     * @param name 目标名称
     * @return 资源清单文本
     */
    public String yaml(String name) {
        requireName(name);
        Node n = client.nodes().withName(name).get();
        if (n != null && n.getMetadata() != null) {
            n.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(n);
    }

    /**
     * 将节点标记为不可调度，不在此步骤驱逐现有 Pod。
     *
     * @param name 目标名称
     */
    public NodeDTO cordon(String name) {
        return setUnschedulable(name, true);
    }

    /**
     * 解除节点的不可调度标记。
     *
     * @param name 目标名称
     */
    public NodeDTO uncordon(String name) {
        return setUnschedulable(name, false);
    }

    private NodeDTO setUnschedulable(String name, boolean v) {
        requireName(name);
        Node updated = client.nodes().withName(name).edit(n -> {
            if (n.getSpec() == null) {
                n.setSpec(new NodeSpec());
            }
            n.getSpec().setUnschedulable(v);
            return n;
        });
        return converter.revert(updated);
    }

    /**
     * 只整体替换本次提交的字段，保留其他调度配置。
     *
     * @param name 节点名称
     * @param labels 新标签，null 保持原值，空映射清空
     * @param taints 新污点，null 保持原值，空列表清空
     * @return 编辑后的节点基础信息，不含额外查询的 GPU 和 Pod 统计
     * @throws CloudPlatformException 名称缺失或污点列表包含空项
     */
    public NodeDTO updateLabelsTaints(String name, Map<String, String> labels, List<NodeTaintDTO> taints) {
        requireName(name);
        if (taints != null && taints.stream().anyMatch(Objects::isNull)) {
            throw new CloudPlatformException(EnumResponseType.INVALID_FORMAT_FAIL, "节点污点列表不能包含空项");
        }
        // 在同一次 edit 中读取当前值，仅修改用户明确提交的字段。
        Node updated = client.nodes().withName(name).edit(node -> {
            if (labels != null) {
                node.getMetadata().setLabels(new LinkedHashMap<>(labels));
            }
            if (taints != null) {
                NodeSpec spec = node.getSpec() == null ? new NodeSpec() : node.getSpec();
                List<Taint> existing = spec.getTaints() == null ? List.of() : spec.getTaints();
                // 按表单顺序重建列表，未改动的 NoExecute 污点保留集群记录的生效时间。
                spec.setTaints(taints.stream().map(row -> toTaint(row, existing))
                        .collect(Collectors.toCollection(ArrayList::new)));
                node.setSpec(spec);
            }
            return node;
        });
        return converter.revert(updated);
    }

    /** 表单将未填写的值回传为空串。键、值和作用方式均相同才能沿用原污点的 timeAdded。 */
    private Taint toTaint(NodeTaintDTO row, List<Taint> existing) {
        for (Taint current : existing) {
            if (current != null && Objects.equals(current.getKey(), row.getKey())
                    && Objects.equals(current.getEffect(), row.getEffect())
                    && Objects.toString(current.getValue(), "").equals(Objects.toString(row.getValue(), ""))) {
                return current;
            }
        }
        return new TaintBuilder().withKey(row.getKey()).withValue(row.getValue()).withEffect(row.getEffect()).build();
    }

    /**
     * 预览节点驱逐影响。
     *
     * @param name 要预览驱逐影响的节点名称
     * @param options 本次预览允许的驱逐选项，空集合表示跳过含 emptyDir 的 Pod 且遵守中断预算
     * @return 按工作负载汇总的预期操作及影响，预览不会驱逐或删除 Pod
     */
    public NodeDrainPreviewDTO preview(String name, EnumSet<DrainOption> options) {
        // 先校验节点并取得当前 Pod，再按本次选项估算跳过条件和预算影响。
        return new DrainImpact(client).preview(nodePods(name), options);
    }

    private List<Pod> nodePods(String name) {
        requireName(name);
        Node node = client.nodes().withName(name).get();
        if (node == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "节点不存在：" + name);
        }
        if (node.getMetadata().getDeletionTimestamp() != null) {
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED, "节点正在删除：" + name);
        }
        return client.pods().inAnyNamespace()
                .list(new ListOptionsBuilder().withFieldSelector("spec.nodeName=" + name).build()).getItems();
    }

    /**
     * 按照请求中的驱逐条件处理节点上的 Pod。
     *
     * @param name 要执行驱逐的节点名称
     * @param options 本次执行允许的驱逐选项，允许处理 emptyDir 与允许预算阻断后删除相互独立
     * @return 逐个 Pod 汇总的驱逐、跳过及失败结果
     */
    public NodeDrainResultDTO drain(String name, EnumSet<DrainOption> options) {
        NodeDrainResultDTO result = new NodeDrainResultDTO();
        for (Pod pod : nodePods(name)) {
            ObjectMeta md = pod.getMetadata();
            String key = md.getNamespace() + "/" + md.getName();
            // 与预览共用跳过规则，强制选项不能绕过这些限制。
            String skip = DrainImpact.skipReason(pod, options);
            if (skip != null) {
                result.getSkipped().add(key + ": " + skip);
                continue;
            }
            try {
                // 即使启用强制驱逐，也只在确认受中断预算阻止时才尝试带 UID 和版本的删除。
                evict(pod, options);
                result.getEvicted().add(key);
            } catch (RuntimeException ex) {
                // 仅记录当前 Pod 的失败原因，继续驱逐其他符合条件的 Pod。
                log.warn("节点驱逐未完成，Pod={}", key, FailureDiagnostics.diagnostic(ex));
                result.getErrors().add(key + ": " + evictionFailure(ex));
            }
        }
        return result;
    }

    /** 只有集群明确返回中断预算原因时才提示 PDB，普通 429 保留限流状态码。 */
    private static String evictionFailure(RuntimeException failure) {
        if (!(failure instanceof KubernetesClientException rejection)) {
            return MISSING_POD_IDENTITY.equals(failure.getMessage())
                    ? MISSING_POD_IDENTITY : "驱逐未完成，请核对 Pod 状态";
        }
        if (budgetRejection(rejection)) {
            return "受到 Pod 中断预算限制";
        }
        if (rejection.getCode() == 409) {
            return "Pod 驱逐冲突（HTTP 409），请刷新后核对身份和版本";
        }
        return KubernetesRejection.from(rejection).message();
    }

    void evict(Pod pod, EnumSet<DrainOption> drainOptions) {
        ObjectMeta md = pod.getMetadata();
        if (!StringUtils.hasText(md.getUid()) || !StringUtils.hasText(md.getResourceVersion())) {
            throw new IllegalStateException(MISSING_POD_IDENTITY);
        }
        String path = "/api/v1/namespaces/" + md.getNamespace() + "/pods/" + md.getName();
        DeleteOptions options = new DeleteOptionsBuilder().withNewPreconditions()
                .withUid(md.getUid()).withResourceVersion(md.getResourceVersion()).endPreconditions().build();
        Eviction eviction = new EvictionBuilder().withNewMetadata().withName(md.getName())
                .withNamespace(md.getNamespace()).endMetadata().withDeleteOptions(options).build();
        try {
            // PodResource.evict() 将所有 HTTP 429 压成 false，无法区分 PDB 和 API 限流。
            client.raw(path + "/eviction", "POST", eviction);
        } catch (KubernetesClientException ex) {
            if (!drainOptions.contains(DrainOption.FORCE_ON_PDB) || !budgetRejection(ex)) {
                throw ex;
            }
            client.raw(path, "DELETE", options);
        }
    }

    static boolean budgetRejection(KubernetesClientException ex) {
        Status status = ex.getStatus();
        return ex.getCode() == 429 && status != null && status.getDetails() != null
                && status.getDetails().getCauses() != null && status.getDetails().getCauses().stream()
                .anyMatch(c -> c != null && "DisruptionBudget".equals(c.getReason()));
    }


    /** 单节点的 Pod 统计（节点概览用）：只列该节点上的 Pod；没有 Pod 时返回全 0。 */
    public NodePodStatDTO podStat(String nodeName) {
        requireName(nodeName);
        List<NodePodStatDTO> stats = aggregate(client.pods().inAnyNamespace()
                .withField("spec.nodeName", nodeName).list().getItems());
        return stats.stream().filter(s -> nodeName.equals(s.getNodeName())).findFirst().orElseGet(() -> {
            NodePodStatDTO empty = new NodePodStatDTO();
            empty.setNodeName(nodeName);
            return empty;
        });
    }

    /** 集群级 pod 列表按 nodeName 聚合：count + cpu/mem requests 之和。 */
    public List<NodePodStatDTO> listPodStats() {
        List<Pod> pods = client.pods().inAnyNamespace().list().getItems();
        List<NodePodStatDTO> stats = aggregate(pods);
        GpuPodInventory.observeOperands(client, pods, stats);
        return stats;
    }

    /** 包内可见，便于单测：按 nodeName 聚合 count + cpu/mem requests（不依赖 client）。 */
    List<NodePodStatDTO> aggregate(List<Pod> pods) {
        Map<String, NodePodStatDTO> byNode = new ConcurrentHashMap<>();
        for (Pod pod : pods) {
            if (pod.getSpec() == null || !StringUtils.hasText(pod.getSpec().getNodeName())) {
                continue;
            }
            String nodeName = pod.getSpec().getNodeName();
            NodePodStatDTO stat = byNode.computeIfAbsent(nodeName, ignored -> new NodePodStatDTO());
            stat.setPodCount(stat.getPodCount() + 1);
            String reason = ClusterAggregationOperations.abnormalReason(pod);
            String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
            // 终态 Pod 仍参与数量和容器资源统计，但不再占用 GPU。
            if (!"Succeeded".equals(phase) && !"Failed".equals(phase)) {
                addGpuRequests(stat, pod);
            }
            if ("Pending".equals(reason)) {
                stat.setPodPending(stat.getPodPending() + 1);
            } else if (reason == null && "Running".equals(phase)) {
                stat.setPodRunning(stat.getPodRunning() + 1);
            } else if (reason == null && "Succeeded".equals(phase)) {
                stat.setPodSucceeded(stat.getPodSucceeded() + 1);
            }
            // CPU 和内存只累加普通容器，GPU 另按有效请求统计。
            addContainerResources(stat, pod.getSpec().getContainers());
        }
        List<NodePodStatDTO> out = new ArrayList<>();
        byNode.forEach((node, stat) -> {
            stat.setNodeName(node);
            if (stat.getDeviceRequests() == null) {
                stat.setDeviceRequests(Map.of());
            }
            stat.setPodAbnormal(stat.getPodCount() - stat.getPodRunning() - stat.getPodPending() - stat.getPodSucceeded());
            out.add(stat);
        });
        return out;
    }

    /** 未请求设备时不创建容器绑定表，保留“未观测”与空表的区别。 */
    private static void addGpuRequests(NodePodStatDTO stat, Pod pod) {
        Map<String, Long> requests = GpuPodInventory.requests(pod);
        if (!requests.isEmpty()) {
            if (stat.getDeviceContainers() == null) {
                stat.setDeviceContainers(new LinkedHashMap<>());
            }
            GpuPodInventory.bindings(pod, stat.getDeviceContainers());
        }
        if (stat.getDeviceRequests() == null) {
            stat.setDeviceRequests(new LinkedHashMap<>());
        }
        requests.forEach((key, count) -> stat.getDeviceRequests().merge(key, count, Long::sum));
    }

    /** 请求和上限独立累计，CPU 统一为毫核，内存统一为字节。 */
    private void addContainerResources(NodePodStatDTO stat, List<Container> containers) {
        if (containers == null) {
            return;
        }
        for (Container c : containers) {
            Map<String, Quantity> req = c.getResources() != null ? c.getResources().getRequests() : null;
            if (req != null) {
                stat.setCpuRequestMillicores(stat.getCpuRequestMillicores() + cpuToMilli(req.get("cpu")));
                stat.setMemRequestBytes(stat.getMemRequestBytes() + memToBytes(req.get("memory")));
            }
            Map<String, Quantity> lim = c.getResources() != null ? c.getResources().getLimits() : null;
            if (lim != null) {
                stat.setCpuLimitMillicores(stat.getCpuLimitMillicores() + cpuToMilli(lim.get("cpu")));
                stat.setMemLimitBytes(stat.getMemLimitBytes() + memToBytes(lim.get("memory")));
            }
        }
    }

    /** "200m"→200；"1"→1000；"0.5"→500。milli 判定看 format（"m"），amount 是纯数字。 */
    private long cpuToMilli(Quantity q) {
        if (q == null) {
            return 0L;
        }
        if ("m".equals(q.getFormat())) {
            return Long.parseLong(q.getAmount());
        }
        return (long) Math.round(Double.parseDouble(q.getAmount()) * 1000);
    }

    /** 按完整 Quantity 区分十进制和二进制单位，正的不足一字节部分向上取整。 */
    private long memToBytes(Quantity quantity) {
        if (quantity == null) {
            return 0L;
        }
        return QuantityUtil.toBase(quantity).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    /** 节点相关事件（跨命名空间全量拉取后内存过滤）：
     *  ① 节点自身：involvedObject.kind=Node && name=&lt;name&gt;；
     *  ② 该节点 kubelet 上报：reportingInstance / source.host ∈ {node.name, kubernetes.io/hostname label}。
     *  v1.Event 的 fieldSelector 不支持 source.host，无法服务端过滤，只能全量（事件有 ~1h TTL，量可控）。 */
    public List<NodeEventDTO> listEvents(String name) {
        requireName(name);
        // 节点身份集合：node.name + hostname label（source.host/reportingInstance 常为主机名而非 FQDN）
        Set<String> identities = new HashSet<>();
        identities.add(name);
        Node node = client.nodes().withName(name).get();
        if (node != null && node.getMetadata() != null && node.getMetadata().getLabels() != null) {
            String hostname = node.getMetadata().getLabels().get("kubernetes.io/hostname");
            if (StringUtils.hasText(hostname)) {
                identities.add(hostname);
            }
        }

        List<Event> events;
        try {
            events = client.v1().events().inAnyNamespace().list().getItems();
        } catch (Exception e) {
            return new ArrayList<>();
        }

        List<NodeEventDTO> out = new ArrayList<>();
        for (Event e : events) {
            ObjectReference io = e.getInvolvedObject();
            boolean nodeSelf = io != null && "Node".equals(io.getKind()) && name.equals(io.getName());
            String reportingInstance = e.getReportingInstance();
            String sourceHost = e.getSource() != null ? e.getSource().getHost() : null;
            boolean onThisNode = (reportingInstance != null && identities.contains(reportingInstance))
                    || (sourceHost != null && identities.contains(sourceHost));
            if (!nodeSelf && !onThisNode) {
                continue;
            }
            NodeEventDTO d = new NodeEventDTO();
            d.setReason(e.getReason());
            d.setMessage(e.getMessage());
            d.setType(e.getType());
            d.setCount(e.getCount());
            if (e.getFirstTimestamp() != null) {
                d.setFirstTimestamp(e.getFirstTimestamp());
            }
            if (e.getLastTimestamp() != null) {
                d.setLastTimestamp(e.getLastTimestamp());
            }
            if (io != null) {
                d.setKind(io.getKind());
                d.setObjectName(io.getName());
                d.setNamespace(io.getNamespace());
            }
            out.add(d);
        }
        return out;
    }

    private void requireName(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
    }
}
