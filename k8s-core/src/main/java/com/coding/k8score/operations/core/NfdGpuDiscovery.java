package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Confirm hardware from the NFD worker's PCI inventory when the node labels alone are inconclusive. */
@Slf4j
final class NfdGpuDiscovery {
    private static final CustomResourceDefinitionContext FEATURES = new CustomResourceDefinitionContext.Builder()
            .withGroup("nfd.k8s-sigs.io").withVersion("v1alpha1").withKind("NodeFeature")
            .withPlural("nodefeatures").withScope("Namespaced").build();
    private static final String NAMESPACE = "platform.node-restriction.kubernetes.io/gpu-nfd-namespace";
    private static final Set<String> DEFAULT_NAMESPACES = Set.of("gpu-operator", "node-feature-discovery", "kube-system");

    private NfdGpuDiscovery() {}

    /**
     * 核对节点特性发现提供的 GPU 证据是否完整。
     *
     * @param client 访问目标集群的客户端
     */
    static void complete(KubernetesClient client, List<NodeDTO> nodes) {
        Map<String, NodeDTO> pending = new HashMap<>();
        for (NodeDTO node : nodes) {
            // 只补查仍待发现且带有相应特征标签的节点。
            if (node.getGpu() != null && "PENDING".equals(node.getGpu().getDiscovery()) && node.getLabels() != null
                    && node.getLabels().keySet().stream().anyMatch(k -> k.startsWith("feature.node.kubernetes.io/")
                    || k.equals(NAMESPACE))) {
                pending.put(node.getName(), node);
            }
        }
        if (pending.isEmpty()) {
            return;
        }
        try {
            Map<String, Boolean> evidence = new HashMap<>();
            // 先汇总所有可信报告，避免部分读取失败时就修改节点发现状态。
            collectEvidence(client, pending, evidence);
            evidence.forEach((name, present) -> {
                NodeDTO node = pending.get(name);
                if (Boolean.TRUE.equals(present)) {
                    NodeGpuDTO gpu = node.getGpu();
                    gpu.setDiscovery("DISCOVERED");
                    gpu.getReasons().clear();
                    gpu.getReasons().add("NFD PCI 盘点发现 NVIDIA GPU，等待 DRA 驱动发布 ResourceSlice");
                } else if (Boolean.FALSE.equals(present) && !GpuOperatorPolicy.isWslKernel(node.getKernelVersion())
                        && !wslGpuHint(node)) {
                    // WSL exposes the Windows GPU through /dev/dxg, which may not appear in PCI inventory.
                    node.setGpu(null);
                }
            });
        } catch (KubernetesClientException failure) {
            // NFD 权限和 CRD 均可选。其他读取故障保留诊断，缺少报告不能推断节点没有 GPU。
            if (failure.getCode() != 403 && failure.getCode() != 404) {
                log.warn("读取 GPU NodeFeature 报告失败，状态码 {}", failure.getCode());
            }
        }
    }

    /** 同一节点的报告有冲突时保留未知状态，不能据此排除 GPU。 */
    private static void collectEvidence(KubernetesClient client, Map<String, NodeDTO> pending,
                                        Map<String, Boolean> evidence) {
        for (GenericKubernetesResource report : client.genericKubernetesResources(FEATURES).inAnyNamespace().list().getItems()) {
            ObjectMeta md = report.getMetadata();
            if (md == null || md.getName() == null) {
                continue;
            }
            String name = md.getName();
            NodeDTO node = pending.get(name);
            if (node == null || !trustedNamespace(node, md.getNamespace())
                    || md.getLabels() == null || !name.equals(md.getLabels().get("nfd.node.kubernetes.io/node-name"))
                    || md.getAnnotations() == null) {
                continue;
            }
            String version = md.getAnnotations().get("nfd.node.kubernetes.io/worker.version");
            if (version == null || version.isBlank()) {
                continue;
            }
            Boolean present = pciGpu(report);
            if (evidence.containsKey(name) && !Objects.equals(evidence.get(name), present)) {
                present = null;
            }
            evidence.put(name, present);
        }
    }

    static boolean wslGpuHint(NodeDTO node) {
        Map<String, String> labels = node.getLabels();
        return labels != null && ("wsl-dxg-manual".equals(labels.get("platform.coding.com/gpu-discovery"))
                || (GpuOperatorPolicy.isWslKernel(node.getKernelVersion())
                && ("wsl-dxg".equals(labels.get("platform.coding.com/gpu-discovery"))
                || "true".equals(labels.get("feature.node.kubernetes.io/pci-10de.present")))));
    }

    private static boolean trustedNamespace(NodeDTO node, String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return false;
        }
        String selected = node.getLabels().get(NAMESPACE);
        return selected == null ? DEFAULT_NAMESPACES.contains(namespace) : selected.equals(namespace);
    }

    static Boolean pciGpu(GenericKubernetesResource report) {
        Object next = report.getAdditionalProperties();
        for (String field : List.of("spec", "features", "instances", "pci.device", "elements")) {
            if (!(next instanceof Map<?, ?> fields)) {
                return null;
            }
            next = fields.get(field);
        }
        if (!(next instanceof List<?> devices) || devices.isEmpty()) {
            return null;
        }
        boolean complete = true;
        for (Object device : devices) {
            if (!(device instanceof Map<?, ?> entry) || !(entry.get("attributes") instanceof Map<?, ?> attrs)
                    || !(attrs.get("vendor") instanceof String vendor) || !(attrs.get("class") instanceof String pciClass)
                    || !vendor.matches("(?i)[0-9a-f]{4}") || !pciClass.matches("(?i)(?:[0-9a-f]{2}){1,3}")) {
                complete = false;
                continue;
            }
            if ("10de".equalsIgnoreCase(vendor) && (pciClass.startsWith("03") || pciClass.startsWith("12"))) {
                return true;
            }
        }
        return complete ? Boolean.FALSE : null;
    }
}
