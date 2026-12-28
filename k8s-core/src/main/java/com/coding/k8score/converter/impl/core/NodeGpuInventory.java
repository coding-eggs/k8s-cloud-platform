package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.NodeGpuDTO;

import java.time.Instant;
import java.util.Map;

/** 从节点标签提取 GPU 发现线索及驱动、工具包的归属信息。 */
final class NodeGpuInventory {
    private static final String BASE = "platform.node-restriction.kubernetes.io/gpu-";
    private NodeGpuInventory() {}

    /** 只用节点标签判断发现状态和归属，整卡供给仍由后续 ResourceSlice 清单确认。 */
    static NodeGpuDTO observe(Map<String, String> labels) {
        String product = labels.get("nvidia.com/gpu.product");
        boolean hardware = product != null || "true".equals(labels.get("nvidia.com/gpu.present"))
                || labels.entrySet().stream().anyMatch(e -> "true".equals(e.getValue())
                    && e.getKey().matches("feature[.]node[.]kubernetes[.]io/pci-(03[0-9a-f]{0,2}|12[0-9a-f]{0,2})_10de([._].*)?[.]present"));
        if (!hardware && ("false".equals(labels.get("nvidia.com/gpu.present"))
                || "absent".equals(labels.get(BASE + "hardware")))) {
            return null;
        }
        NodeGpuDTO gpu = new NodeGpuDTO();
        gpu.setObservedAt(Instant.now().toString());
        gpu.setProduct(product);
        gpu.setDiscovery(hardware ? "DISCOVERED" : "PENDING");
        gpu.setMode("UNKNOWN");
        // 驱动归属同时参考 NVIDIA 部署开关和管理员标记的宿主机基线。
        owner(gpu.getDriver(), labels.get("nvidia.com/gpu.deploy.driver"), labels.get(BASE + "driver-owner"));
        gpu.getToolkit().setExpected("EXTERNAL");
        if ("host".equals(labels.get(BASE + "toolkit-owner"))) {
            gpu.getToolkit().setObserved("EXTERNAL");
            gpu.getToolkit().setEvidence("管理员标记宿主机基线");
            gpu.getToolkit().setVersion(labels.get(BASE + "toolkit-version"));
        }
        gpu.getDriver().setVersion(labels.get("nvidia.com/cuda.driver-version.full"));
        if ("PENDING".equals(gpu.getDiscovery())) {
            gpu.getReasons().add("true".equals(labels.get("feature.node.kubernetes.io/pci-10de.present"))
                    ? "已发现 NVIDIA PCI 设备，GPU 类别待确认" : "尚无硬件发现结果");
            return gpu;
        }
        gpu.getReasons().add("尚未发现可用的 DRA 整卡 ResourceSlice");
        return gpu;
    }

    private static void owner(NodeGpuDTO.Owner owner, String deploy, String baseline) {
        if ("true".equals(deploy)) {
            owner.setExpected("OPERATOR");
        }
        if ("false".equals(deploy)) {
            owner.setExpected("NOT_DEPLOYED");
        }
        if ("pre-installed".equals(deploy) || ("host".equals(baseline) && deploy == null)) {
            owner.setExpected("EXTERNAL");
        }
        if ("pre-installed".equals(deploy) || "host".equals(baseline)) {
            owner.setObserved("EXTERNAL");
            owner.setEvidence("pre-installed".equals(deploy) ? "节点标记 pre-installed" : "管理员标记宿主机基线");
        }
    }
}
