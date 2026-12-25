package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.NodeConditionDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.util.QuantityUtil;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddress;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.NodeSpec;
import io.fabric8.kubernetes.api.model.NodeStatus;
import io.fabric8.kubernetes.api.model.NodeSystemInfo;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Taint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * core/v1 Node DTO 转换器（集群级）。
 * <p>节点不支持平台侧整体 create；{@link #convert} 仅保留 name（供 updateLabelsTaints 定位对象），
 * 实际改由 operations 在 live 对象上 edit。{@link #revert} 做 fabric8 Node → DTO 的完整映射。
 * <p>注意 fabric8 7.6.x 的 {@code NodeStatus} 未建模 podCIDR（无 getter），走 {@code additionalProperties} 兜底读取；
 * taints 在 {@code spec} 上而非 status。
 */
public class CoreV1NodeConverter implements CommonConverter<Node, NodeDTO> {

    /**
     * 将 NodeDTO 转换为 集群资源对象。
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
     * 将 Node 转换为 平台资源视图。
     *
     * @param n 集群返回的资源对象
     * @return 转换后的 NodeDTO，输入为空时返回 null
     */
    @Override
    public NodeDTO revert(Node n) {
        if (n == null) {
            return null;
        }
        NodeDTO d = new NodeDTO();
        ObjectMeta md = n.getMetadata();
        if (md != null) {
            d.setName(md.getName());
            d.setLabels(md.getLabels() != null ? new LinkedHashMap<>(md.getLabels()) : new LinkedHashMap<>());
            if (md.getCreationTimestamp() != null) {
                d.setCreationTime(md.getCreationTimestamp());
            }
            d.setRoles(rolesFromLabels(md.getLabels()));
            if (md.getLabels() != null && md.getLabels().get("kubernetes.io/os") != null) {
                d.setOs(md.getLabels().get("kubernetes.io/os"));
            }
        }
        NodeSpec spec = n.getSpec();
        if (spec != null) {
            d.setUnschedulable(spec.getUnschedulable());
            d.setPodCidr(String.join(",", spec.getPodCIDRs()));
            if (spec.getTaints() != null) {
                List<NodeTaintDTO> ts = new ArrayList<>();
                for (Taint t : spec.getTaints()) {
                    NodeTaintDTO td = new NodeTaintDTO();
                    td.setKey(t.getKey());
                    td.setValue(t.getValue());
                    td.setEffect(t.getEffect());
                    ts.add(td);
                }
                d.setTaints(ts);
            }
        }
        NodeStatus st = n.getStatus();
        if (st != null) {
            NodeSystemInfo info = st.getNodeInfo();
            if (info != null) {
                if (d.getOs() == null) {
                    d.setOs(info.getOperatingSystem());
                }
                d.setKubeletVersion(info.getKubeletVersion());
                d.setArch(info.getArchitecture());
                d.setKernelVersion(info.getKernelVersion());
                d.setContainerRuntimeVersion(info.getContainerRuntimeVersion());
                d.setOsImage(info.getOsImage());
            }
            if (st.getAddresses() != null) {
                for (NodeAddress a : st.getAddresses()) {
                    if ("InternalIP".equals(a.getType())) {
                        d.setInternalIp(a.getAddress());
                    } else if ("ExternalIP".equals(a.getType())) {
                        d.setExternalIp(a.getAddress());
                    }
                }
            }
            Map<String, Quantity> cap = st.getCapacity() != null ? st.getCapacity() : Map.of();
            Map<String, Quantity> alloc = st.getAllocatable() != null ? st.getAllocatable() : Map.of();
            TreeSet<String> extended = new TreeSet<>(cap.keySet());
            extended.addAll(alloc.keySet());
            extended.removeIf(key -> !key.contains("/"));
            if (!extended.isEmpty()) {
                d.setExtendedResourceKeys(extended);
            }
            d.setCpuCapacity(QuantityUtil.toBase(cap.get("cpu")));
            d.setMemoryCapacity(QuantityUtil.toBase(cap.get("memory")));
            d.setCpuAllocatable(QuantityUtil.toBase(alloc.get("cpu")));
            d.setMemoryAllocatable(QuantityUtil.toBase(alloc.get("memory")));
            if (alloc.get("pods") != null) {
                d.setPodsLimit(Long.parseLong(alloc.get("pods").getAmount()));
            }
            if (st.getConditions() != null) {
                List<NodeConditionDTO> conds = new ArrayList<>();
                for (NodeCondition c : st.getConditions()) {
                    NodeConditionDTO cd = new NodeConditionDTO();
                    cd.setType(c.getType());
                    cd.setStatus(c.getStatus());
                    cd.setReason(c.getReason());
                    cd.setMessage(c.getMessage());
                    cd.setLastHeartbeatTime(c.getLastHeartbeatTime());
                    cd.setLastTransitionTime(c.getLastTransitionTime());
                    conds.add(cd);
                    if ("Ready".equals(c.getType())) {
                        d.setStatus(c.getStatus());
                    }
                }
                d.setConditions(conds);
            }
        }
        d.setGpu(NodeGpuInventory.observe(n));
        return d;
    }

    /** node-role.kubernetes.io/&lt;role&gt; 的 &lt;role&gt; 集合。 */
    private List<String> rolesFromLabels(Map<String, String> labels) {
        if (labels == null) {
            return new ArrayList<>();
        }
        List<String> roles = new ArrayList<>();
        for (String k : labels.keySet()) {
            if (k.startsWith("node-role.kubernetes.io/")) {
                roles.add(k.substring("node-role.kubernetes.io/".length()));
            }
        }
        return roles;
    }

}
