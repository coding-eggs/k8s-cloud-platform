package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.Quantity;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

final class NodeGpuInventory {
    private static final String GPU = "nvidia.com/gpu";
    // Administrator-maintained inventory bindings, in the kubelet-restricted label namespace.
    private static final String BASE = "platform.node-restriction.kubernetes.io/gpu-";
    private static final Pattern MEMORY = Pattern.compile("(?:^|[-_ ])([0-9]{1,3})GB(?:$|[-_ ])", Pattern.CASE_INSENSITIVE);
    private static final Map<String, Long> KNOWN_MEMORY = Map.of(
            "nvidia-geforce-rtx-3090", 24L, "nvidia-geforce-rtx-4090", 24L, "nvidia-geforce-rtx-5090", 32L);

    private NodeGpuInventory() {}

    static NodeGpuDTO observe(Node node) {
        Map<String, String> labels = node.getMetadata() == null ? Map.of() : node.getMetadata().getLabels();
        var status = node.getStatus();
        Map<String, Quantity> cap = status == null ? Map.of() : status.getCapacity();
        Map<String, Quantity> alloc = status == null ? Map.of() : status.getAllocatable();
        var keys = new TreeSet<>(cap.keySet());
        keys.addAll(alloc.keySet());
        String custom = labels.get(BASE + "resource");
        String domain = labels.getOrDefault(BASE + "resource-domain", "nvidia.com");
        keys.removeIf(k -> !k.equals(GPU) && !k.equals(GPU + ".shared") && !k.startsWith("nvidia.com/mig-")
                && !(custom != null && k.equals(domain + "/" + custom)));
        String product = labels.get(GPU + ".product");
        boolean hardware = product != null || "true".equals(labels.get(GPU + ".present"))
                || labels.entrySet().stream().anyMatch(e -> "true".equals(e.getValue())
                    && e.getKey().matches("feature[.]node[.]kubernetes[.]io/pci-(03[0-9a-f]{0,2}|12[0-9a-f]{0,2})_10de([._].*)?[.]present"));
        if (keys.isEmpty() && !hardware && ("false".equals(labels.get(GPU + ".present"))
                || "absent".equals(labels.get(BASE + "hardware")))) return null;
        var gpu = new NodeGpuDTO();
        gpu.setObservedAt(Instant.now().toString());
        gpu.setDiscovery(keys.isEmpty() ? (hardware ? "DISCOVERED" : "PENDING") : "REPORTED");
        gpu.setProduct(product);
        gpu.setMemoryMiB(positive(labels.get(GPU + ".memory")));
        for (String key : keys) {
            var r = new NodeGpuDTO.Resource();
            if (cap.containsKey(key)) r.setCapacity(cap.get(key).getNumericalAmount().longValueExact());
            if (alloc.containsKey(key)) r.setAllocatable(alloc.get(key).getNumericalAmount().longValueExact());
            gpu.getResources().put(key, r);
        }
        gpu.setMode(mode(labels, keys));
        if ("PENDING".equals(gpu.getDiscovery())) {
            gpu.getReasons().add("true".equals(labels.get("feature.node.kubernetes.io/pci-10de.present"))
                    ? "已发现 NVIDIA PCI 设备，GPU 类别待确认" : "尚无硬件发现结果");
            return gpu;
        }
        if (keys.isEmpty()) gpu.getReasons().add("设备插件尚未上报资源");
        if (!"WHOLE".equals(gpu.getMode())) gpu.getReasons().add("仅明确为整卡的资源参与规格目录与剩余卡数计算");
        if (gpu.getMemoryMiB() == null) gpu.getReasons().add("节点未上报有效的驱动实测显存");
        if (product != null && !product.isBlank()) {
            String slug = product.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
            if (slug.startsWith("geforce-") || slug.startsWith("a100-")) slug = "nvidia-" + slug;
            var match = MEMORY.matcher(product);
            Long gb = positive(labels.get(BASE + "memory-gb"));
            if (gb == null) gb = match.find() ? Long.valueOf(match.group(1)) : KNOWN_MEMORY.get(slug);
            gpu.setNominalGb(gb);
            boolean conflictingMemory = gb != null && gpu.getMemoryMiB() != null && gpu.getMemoryMiB() > gb * 1024;
            if (conflictingMemory) gpu.getReasons().add("实测显存超过标称档位，请核对型号和节点基线");
            if (!conflictingMemory && gb != null && "WHOLE".equals(gpu.getMode()) && keys.size() == 1
                    && !product.toLowerCase(Locale.ROOT).contains("mixed")) {
                gpu.setSpecId(slug.endsWith("-" + gb + "gb") ? slug : slug + "-" + gb + "gb");
                gpu.getSelector().put(GPU + ".product", product);
                for (String key : new String[]{GPU + ".sharing-strategy", BASE + "mode", BASE + "memory-gb", BASE + "pool"}) {
                    if (labels.containsKey(key)) gpu.getSelector().put(key, labels.get(key));
                }
            }
        }
        if (gpu.getNominalGb() == null) gpu.getReasons().add("缺少可核验的型号或标称显存档位");
        if (keys.size() > 1) gpu.getReasons().add("同一节点有多个设备资源键，未归入单一整卡规格");
        owner(gpu.getDriver(), labels.get("nvidia.com/gpu.deploy.driver"), labels.get(BASE + "driver-owner"));
        owner(gpu.getToolkit(), labels.get("nvidia.com/gpu.deploy.container-toolkit"), labels.get(BASE + "toolkit-owner"));
        gpu.getDriver().setVersion(labels.get("nvidia.com/cuda.driver-version.full"));
        return gpu;
    }

    private static String mode(Map<String, String> labels, java.util.Set<String> keys) {
        String strategy = labels.getOrDefault(GPU + ".sharing-strategy", "");
        String product = labels.getOrDefault(GPU + ".product", "").toUpperCase(Locale.ROOT);
        if ("true".equals(labels.get("nvidia.com/vgpu.present"))) return "VGPU";
        if (keys.stream().anyMatch(k -> k.startsWith("nvidia.com/mig-")) || product.contains("-MIG-")
                || labels.containsKey(GPU + ".slices.gi")) return "MIG";
        boolean migDisabled = "false".equals(labels.get("nvidia.com/mig.capable"))
                || ("all-disabled".equals(labels.get("nvidia.com/mig.config"))
                && "success".equals(labels.get("nvidia.com/mig.config.state")));
        if (!migDisabled && "single".equals(labels.get("nvidia.com/mig.strategy"))) return "UNKNOWN";
        if ("mps".equals(strategy)) return "MPS";
        if ("time-slicing".equals(strategy)) return "TIME_SLICING";
        Long replicas = positive(labels.getOrDefault(GPU + ".replicas", "1"));
        if (keys.contains(GPU + ".shared") || product.endsWith("-SHARED")
                || replicas == null || replicas > 1) return "SHARED";
        if (!strategy.isEmpty() && !"none".equals(strategy)) return "UNKNOWN";
        String baseline = labels.get(BASE + "mode");
        if (baseline != null && !"whole".equals(baseline)) return "UNKNOWN";
        if ("whole".equals(labels.get(BASE + "mode")) || "none".equals(strategy)) return "WHOLE";
        return "UNKNOWN";
    }

    private static Long positive(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,8}")) return null;
        return Long.valueOf(value);
    }

    private static void owner(NodeGpuDTO.Owner owner, String deploy, String baseline) {
        if ("true".equals(deploy)) owner.setExpected("OPERATOR");
        if ("false".equals(deploy)) owner.setExpected("NOT_DEPLOYED");
        if ("pre-installed".equals(deploy) || ("host".equals(baseline) && deploy == null)) owner.setExpected("EXTERNAL");
        if ("pre-installed".equals(deploy) || "host".equals(baseline)) {
            owner.setObserved("EXTERNAL");
            owner.setEvidence("pre-installed".equals(deploy) ? "节点标记 pre-installed" : "管理员标记宿主机基线");
        }
    }
}
