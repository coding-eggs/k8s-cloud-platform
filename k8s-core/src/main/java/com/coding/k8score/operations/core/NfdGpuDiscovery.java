package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Confirm hardware from the NFD worker's PCI inventory when the node labels alone are inconclusive. */
final class NfdGpuDiscovery {
    private static final CustomResourceDefinitionContext FEATURES = new CustomResourceDefinitionContext.Builder()
            .withGroup("nfd.k8s-sigs.io").withVersion("v1alpha1").withKind("NodeFeature")
            .withPlural("nodefeatures").withScope("Namespaced").build();
    private static final String NAMESPACE = "platform.node-restriction.kubernetes.io/gpu-nfd-namespace";

    private NfdGpuDiscovery() {}

    static void complete(KubernetesClient client, List<NodeDTO> nodes) {
        Map<String, NodeDTO> pending = new HashMap<>();
        for (var node : nodes) {
            if (node.getGpu() != null && "PENDING".equals(node.getGpu().getDiscovery()) && node.getLabels() != null
                    && node.getLabels().keySet().stream().anyMatch(k -> k.startsWith("feature.node.kubernetes.io/")
                    || k.equals(NAMESPACE))) pending.put(node.getName(), node);
        }
        if (pending.isEmpty()) return;
        try {
            for (var report : client.genericKubernetesResources(FEATURES).inAnyNamespace().list().getItems()) {
                var md = report.getMetadata();
                var node = pending.get(md.getName());
                if (node == null || node.getGpu() == null || !"PENDING".equals(node.getGpu().getDiscovery())
                        || !md.getName().equals(md.getLabels().get("nfd.node.kubernetes.io/node-name"))
                        || !md.getAnnotations().containsKey("nfd.node.kubernetes.io/worker.version")) continue;
                String ns = node.getLabels().getOrDefault(NAMESPACE, "node-feature-discovery");
                if (!ns.equals(md.getNamespace()) && !"kube-system".equals(md.getNamespace())) continue;
                Boolean present = pciGpu(report);
                if (Boolean.FALSE.equals(present)) node.setGpu(null);
                if (Boolean.TRUE.equals(present)) {
                    var gpu = node.getGpu();
                    gpu.setDiscovery("DISCOVERED");
                    gpu.getReasons().clear();
                    gpu.getReasons().add("NFD PCI 盘点发现 NVIDIA GPU，等待设备插件上报");
                }
            }
        } catch (KubernetesClientException ignored) {
            // Discovery RBAC and CRD are optional; absence of the report is not a negative result.
        }
    }

    static Boolean pciGpu(GenericKubernetesResource report) {
        Object next = report.getAdditionalProperties();
        for (String field : List.of("spec", "features", "instances", "pci.device", "elements")) {
            if (!(next instanceof Map<?, ?> fields)) return null;
            next = fields.get(field);
        }
        if (!(next instanceof List<?> devices) || devices.isEmpty()) return null;
        boolean complete = true;
        for (var device : devices) {
            if (!(device instanceof Map<?, ?> entry) || !(entry.get("attributes") instanceof Map<?, ?> attrs)
                    || !(attrs.get("vendor") instanceof String vendor) || !(attrs.get("class") instanceof String pciClass)
                    || !vendor.matches("(?i)[0-9a-f]{4}") || !pciClass.matches("(?i)[0-9a-f]{2,6}")) {
                complete = false;
                continue;
            }
            if ("10de".equalsIgnoreCase(vendor) && (pciClass.startsWith("03") || pciClass.startsWith("12"))) return true;
        }
        return complete ? Boolean.FALSE : null;
    }
}
