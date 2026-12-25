package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.NodeAddressDTO;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeDrainResultDTO;
import com.coding.common.models.k8s.dto.NodeEventDTO;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.k8score.converter.CommonConverter;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ListOptionsBuilder;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddress;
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
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * core/v1 Node 操作（集群级）。节点无平台侧 create/delete；提供 cordon/uncordon、drain、标签+Taint 编辑、
 * 按节点 Pod 聚合、节点事件。所有 K8s 语义都收在这里，k8s-server 只做边界透传。
 */
public class CoreV1NodeOperations {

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
        DraInventory.populate(client, nodes);
        return nodes;
    }

    /** 读取节点与设备切片，并将切片读取是否完整传给设备清单构造逻辑。 */
    public GpuDeviceClass.Inventory gpuInventory() {
        List<NodeDTO> nodes = readNodes(null, null);
        boolean complete = DraInventory.populate(client, nodes);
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
        List<NodeDTO> nodes = client.nodes().list(o).getItems().stream().map(converter::revert).toList();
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
     * 窄投影的纯函数部分（供单测）。无 status 的节点（刚注册）不抛异常：两个 IP 为 null、ready=false，
     * 由前端跳过 —— 它有 IP 才可能被选为直连 host。
     */
    public List<NodeAddressDTO> projectAddresses(List<Node> nodes) {
        List<NodeAddressDTO> out = new ArrayList<>();
        if (nodes == null) {
            return out;
        }
        for (Node n : nodes) {
            NodeAddressDTO dto = new NodeAddressDTO();
            dto.setName(n.getMetadata() != null ? n.getMetadata().getName() : null);
            dto.setReady(false);
            NodeStatus st = n.getStatus();
            if (st != null) {
                if (st.getAddresses() != null) {
                    for (NodeAddress a : st.getAddresses()) {
                        if ("InternalIP".equals(a.getType())) {
                            dto.setInternalIp(a.getAddress());
                        } else if ("ExternalIP".equals(a.getType())) {
                            dto.setExternalIp(a.getAddress());
                        }
                    }
                }
                if (st.getConditions() != null) {
                    for (NodeCondition c : st.getConditions()) {
                        if ("Ready".equals(c.getType())) {
                            dto.setReady("True".equals(c.getStatus()));
                        }
                    }
                }
            }
            out.add(dto);
        }
        return out;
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

    /** 整体替换标签 + Taint（前端提交全量）。 */
    public NodeDTO updateLabelsTaints(String name, Map<String, String> labels, List<NodeTaintDTO> taints) {
        requireName(name);
        Node updated = client.nodes().withName(name).edit(n -> {
            n.getMetadata().setLabels(labels != null ? new LinkedHashMap<>(labels) : new LinkedHashMap<>());
            if (n.getSpec() == null) {
                n.setSpec(new NodeSpec());
            }
            List<Taint> ts = new ArrayList<>();
            if (taints != null) {
                for (NodeTaintDTO t : taints) {
                    ts.add(new TaintBuilder().withKey(t.getKey()).withValue(t.getValue()).withEffect(t.getEffect()).build());
                }
            }
            n.getSpec().setTaints(ts);
            return n;
        });
        return converter.revert(updated);
    }

    /**
     * 预览节点驱逐影响。
     *
     * @param name 目标名称
     */
    public NodeDrainPreviewDTO preview(String name, boolean deleteEmptyDir, boolean force) {
        return new DrainImpact(client).preview(nodePods(name), deleteEmptyDir, force);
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
     * @param name 目标名称
     */
    public NodeDrainResultDTO drain(String name, boolean force, boolean deleteEmptyDir) {
        NodeDrainResultDTO result = new NodeDrainResultDTO();
        for (Pod pod : nodePods(name)) {
            ObjectMeta md = pod.getMetadata();
            String key = md.getNamespace() + "/" + md.getName();
            String skip = DrainImpact.skipReason(pod, deleteEmptyDir);
            if (skip != null) {
                result.getSkipped().add(key + ": " + skip);
                continue;
            }
            try {
                evict(pod, force);
                result.getEvicted().add(key);
            } catch (RuntimeException ex) {
                result.getErrors().add(key + ": " + ex.getMessage());
            }
        }
        return result;
    }

    void evict(Pod pod, boolean force) {
        ObjectMeta md = pod.getMetadata();
        if (!StringUtils.hasText(md.getUid()) || !StringUtils.hasText(md.getResourceVersion())) {
            throw new IllegalStateException("缺少 Pod 身份或版本，请刷新");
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
            if (!force || !budgetRejection(ex)) {
                throw ex;
            }
            client.raw(path, "DELETE", options);
        }
    }

    static boolean budgetRejection(KubernetesClientException ex) {
        Status status = ex.getStatus();
        return ex.getCode() == 429 && status != null && status.getDetails() != null
                && status.getDetails().getCauses().stream().anyMatch(c -> "DisruptionBudget".equals(c.getReason()));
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
        // [count, cpuMilli, memBytes, cpuLimitMilli, memLimitBytes, running, pending, succeeded]
        Map<String, Map<String, Set<String>>> bindings = new LinkedHashMap<>();
        Map<String, Map<String, Long>> devices = new LinkedHashMap<>();
        Map<String, long[]> byNode = new ConcurrentHashMap<>();
        for (Pod pod : pods) {
            if (pod.getSpec() == null || !StringUtils.hasText(pod.getSpec().getNodeName())) {
                continue;
            }
            String nodeName = pod.getSpec().getNodeName();
            long[] acc = byNode.computeIfAbsent(nodeName, k -> new long[8]);
            acc[0]++;
            String reason = ClusterAggregationOperations.abnormalReason(pod);
            String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
            if (!"Succeeded".equals(phase) && !"Failed".equals(phase)) {
                Map<String, Long> requests = GpuPodInventory.requests(pod);
                if (!requests.isEmpty()) {
                    GpuPodInventory.bindings(pod,
                            bindings.computeIfAbsent(nodeName, ignored -> new LinkedHashMap<>()));
                }
                Map<String, Long> totals = devices.computeIfAbsent(nodeName, ignored -> new LinkedHashMap<>());
                requests.forEach((key, count) -> totals.merge(key, count, Long::sum));
            }
            if ("Pending".equals(reason)) {
                acc[6]++;
            } else if (reason == null && "Running".equals(phase)) {
                acc[5]++;
            } else if (reason == null && "Succeeded".equals(phase)) {
                acc[7]++;
            }
            List<Container> containers = pod.getSpec().getContainers();
            if (containers == null) {
                continue;
            }
            for (Container c : containers) {
                Map<String, Quantity> req = c.getResources() != null ? c.getResources().getRequests() : null;
                if (req != null) {
                    acc[1] += cpuToMilli(req.get("cpu"));
                    acc[2] += memToBytes(req.get("memory"));
                }
                Map<String, Quantity> lim = c.getResources() != null ? c.getResources().getLimits() : null;
                if (lim != null) {
                    acc[3] += cpuToMilli(lim.get("cpu"));
                    acc[4] += memToBytes(lim.get("memory"));
                }
            }
        }
        List<NodePodStatDTO> out = new ArrayList<>();
        byNode.forEach((node, a) -> {
            NodePodStatDTO s = new NodePodStatDTO();
            s.setNodeName(node);
            s.setDeviceRequests(devices.getOrDefault(node, Map.of()));
            s.setDeviceContainers(bindings.get(node));
            s.setPodCount(a[0]);
            s.setCpuRequestMillicores(a[1]);
            s.setMemRequestBytes(a[2]);
            s.setCpuLimitMillicores(a[3]);
            s.setMemLimitBytes(a[4]);
            s.setPodRunning(a[5]);
            s.setPodPending(a[6]);
            s.setPodSucceeded(a[7]);
            s.setPodAbnormal(a[0] - a[5] - a[6] - a[7]);
            out.add(s);
        });
        return out;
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

    private long memToBytes(Quantity q) {
        if (q == null) {
            return 0L;
        }
        String f = q.getFormat();
        double n = Double.parseDouble(q.getAmount());
        return switch (f == null ? "" : f) {
            case "m" -> (long) (n / 1024);
            case "k", "K" -> (long) (n * 1024);
            case "M", "Mi" -> (long) (n * 1024 * 1024);
            case "G", "Gi" -> (long) (n * 1024L * 1024 * 1024);
            case "T", "Ti" -> (long) (n * 1024L * 1024 * 1024 * 1024);
            default -> (long) n; // 纯字节
        };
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
