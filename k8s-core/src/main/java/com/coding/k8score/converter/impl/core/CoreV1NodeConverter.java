package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.NodeConditionDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.util.QuantityUtil;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.NodeSpec;
import io.fabric8.kubernetes.api.model.NodeStatus;
import io.fabric8.kubernetes.api.model.NodeSystemInfo;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Taint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * core/v1 Node DTO 转换器（集群级）。
 * <p>写入只保留定位节点的名称，标签与污点由执行层在现有节点上编辑。
 * 读取时从 metadata 提取身份和标签，从 spec 读取调度配置和 Pod 网段，从 status 读取运行状态。
 */
@Slf4j
public class CoreV1NodeConverter implements CommonConverter<Node, NodeDTO> {

    /**
     * 构造仅含节点名称的集群资源对象。
     *
     * @param dto 待转换的资源描述
     * @return 转换后的 Node
     */
    @Override
    public Node convert(NodeDTO dto) {
        return new NodeBuilder()
                .withMetadata(new ObjectMetaBuilder().withName(dto.getName()).build())
                .build();
    }

    /**
     * 将集群节点转换为平台资源视图。
     *
     * @param n 集群返回的资源对象
     * @return 转换后的 NodeDTO，输入为空时返回 null
     */
    @Override
    public NodeDTO revert(Node n) {
        if (n == null) {
            return null;
        }
        NodeDTO result = new NodeDTO();
        // 角色和操作系统优先取自标签，缺失的系统信息由 nodeInfo 补齐。
        fillMetadata(result, n.getMetadata());
        // 网段、污点和封锁开关在 spec 中，尚无 status 的节点也要保留。
        fillSpec(result, n.getSpec());
        NodeStatus status = n.getStatus();
        if (status != null) {
            // 补齐内核、运行时等信息，保留标签中已明确的操作系统。
            fillSystemInfo(result, status.getNodeInfo());
            // 与租户直连的地址选择规则一致，两个地址类型各自回退。
            result.setInternalIp(NodeAddresses.preferredIp(status.getAddresses(), "InternalIP"));
            result.setExternalIp(NodeAddresses.preferredIp(status.getAddresses(), "ExternalIP"));
            // 容量与可分配量分别换算，扩展资源键保留两边的并集。
            fillResources(result, status);
            // 详情保留所有有效条件和最后一条 Ready 原文，包括 Unknown。
            fillConditions(result, status.getConditions());
        }
        // 标签只提供发现线索，不能据此将节点计入 DRA 整卡供给。
        Map<String, String> labels = result.getLabels();
        result.setGpu(NodeGpuInventory.observe(labels == null ? Map.of() : labels));
        return result;
    }

    private void fillMetadata(NodeDTO result, ObjectMeta metadata) {
        if (metadata == null) {
            return;
        }
        result.setName(metadata.getName());
        result.setCreationTime(metadata.getCreationTimestamp());
        Map<String, String> labels = metadata.getLabels() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata.getLabels());
        result.setLabels(labels);
        result.setRoles(rolesFromLabels(labels));
        String os = labels.get("kubernetes.io/os");
        if (StringUtils.hasText(os)) {
            result.setOs(os);
        }
    }

    /** 省略调度字段时不推断调度状态，空污点项不影响其余污点的顺序。 */
    private void fillSpec(NodeDTO result, NodeSpec spec) {
        if (spec == null) {
            return;
        }
        result.setUnschedulable(spec.getUnschedulable());
        // 兼容只填 podCIDR 的节点，双栈节点按 podCIDRs 的上报顺序返回。
        String cidrs = spec.getPodCIDRs() == null ? "" : spec.getPodCIDRs().stream()
                .filter(StringUtils::hasText).collect(Collectors.joining(","));
        if (cidrs.isEmpty() && StringUtils.hasText(spec.getPodCIDR())) {
            cidrs = spec.getPodCIDR();
        }
        result.setPodCidr(cidrs.isEmpty() ? null : cidrs);
        if (spec.getTaints() == null) {
            return;
        }
        List<NodeTaintDTO> taints = new ArrayList<>();
        for (Taint taint : spec.getTaints()) {
            if (taint == null) {
                continue;
            }
            NodeTaintDTO dto = new NodeTaintDTO();
            dto.setKey(taint.getKey());
            dto.setValue(taint.getValue());
            dto.setEffect(taint.getEffect());
            taints.add(dto);
        }
        result.setTaints(taints);
    }

    private void fillSystemInfo(NodeDTO result, NodeSystemInfo info) {
        if (info == null) {
            return;
        }
        if (result.getOs() == null) {
            result.setOs(info.getOperatingSystem());
        }
        result.setKubeletVersion(info.getKubeletVersion());
        result.setArch(info.getArchitecture());
        result.setKernelVersion(info.getKernelVersion());
        result.setContainerRuntimeVersion(info.getContainerRuntimeVersion());
        result.setOsImage(info.getOsImage());
    }

    /** 保留缺失容量与零容量的区别，扩展资源键只作为节点资源信息展示。 */
    private void fillResources(NodeDTO result, NodeStatus status) {
        Map<String, Quantity> cap = status.getCapacity() == null ? Map.of() : status.getCapacity();
        Map<String, Quantity> alloc = status.getAllocatable() == null ? Map.of() : status.getAllocatable();
        TreeSet<String> extended = new TreeSet<>(cap.keySet());
        extended.addAll(alloc.keySet());
        extended.removeIf(key -> !key.contains("/"));
        if (!extended.isEmpty()) {
            result.setExtendedResourceKeys(extended);
        }
        // 容量和可分配量各自换算为基础单位，不用节点总容量填补缺失的可分配量。
        result.setCpuCapacity(QuantityUtil.toBase(cap.get("cpu")));
        result.setMemoryCapacity(QuantityUtil.toBase(cap.get("memory")));
        result.setCpuAllocatable(QuantityUtil.toBase(alloc.get("cpu")));
        result.setMemoryAllocatable(QuantityUtil.toBase(alloc.get("memory")));
        // 上限是非负整数，单个异常值不能中断整批节点或编辑后的响应转换。
        result.setPodsLimit(podLimit(alloc.get("pods"), result.getName()));
    }

    /** 按完整 Quantity 换算 Pod 个数，不能精确表示的值按未知处理。 */
    private Long podLimit(Quantity quantity, String name) {
        if (quantity == null) {
            return null;
        }
        try {
            BigDecimal count = QuantityUtil.toBase(quantity);
            if (count.signum() < 0) {
                log.warn("节点 {} 的 Pod 上限为负数，按未知处理", name);
                return null;
            }
            return count.longValueExact();
        } catch (IllegalArgumentException | ArithmeticException error) {
            log.warn("节点 {} 的 Pod 上限无法转换为整数，按未知处理，异常类型={}", name, error.getClass().getSimpleName());
            return null;
        }
    }

    /** 保留条件原文和时间，缺少 Ready 时状态仍为空。 */
    private void fillConditions(NodeDTO result, List<NodeCondition> conditions) {
        if (conditions == null) {
            return;
        }
        List<NodeConditionDTO> rows = new ArrayList<>();
        for (NodeCondition condition : conditions) {
            if (condition == null) {
                continue;
            }
            NodeConditionDTO row = new NodeConditionDTO();
            row.setType(condition.getType());
            row.setStatus(condition.getStatus());
            row.setReason(condition.getReason());
            row.setMessage(condition.getMessage());
            row.setLastHeartbeatTime(condition.getLastHeartbeatTime());
            row.setLastTransitionTime(condition.getLastTransitionTime());
            rows.add(row);
            if ("Ready".equals(condition.getType())) {
                result.setStatus(condition.getStatus());
            }
        }
        result.setConditions(rows);
    }

    /** node-role.kubernetes.io/&lt;role&gt; 的 &lt;role&gt; 集合。 */
    private List<String> rolesFromLabels(Map<String, String> labels) {
        List<String> roles = new ArrayList<>();
        for (String k : labels.keySet()) {
            if (k.startsWith("node-role.kubernetes.io/")) {
                roles.add(k.substring("node-role.kubernetes.io/".length()));
            }
        }
        return roles;
    }

}
