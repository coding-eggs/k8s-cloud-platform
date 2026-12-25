package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.AnyNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证内置与独立节点特性发现服务的识别。 */
class NfdGpuDiscoveryTest {
    @Test
    void acceptsBundledAndStandaloneWorkerInventories() {
        for (String namespace : List.of("gpu-operator", "node-feature-discovery", "kube-system")) {
            NodeDTO node = pending();
            discover(node, report(namespace, "8086"));
            assertThat(node.getGpu()).as(namespace).isNull();
        }
        NodeDTO node = pending();
        discover(node, report("gpu-operator", "10de"));
        assertThat(node.getGpu().getDiscovery()).isEqualTo("DISCOVERED");
    }

    @Test
    void pinnedNamespaceOverridesAllDefaults() {
        NodeDTO node = pending();
        discover(node, report("custom-nfd", "8086"));
        assertThat(node.getGpu().getDiscovery()).isEqualTo("PENDING");
        node.getLabels().put("platform.node-restriction.kubernetes.io/gpu-nfd-namespace", "custom-nfd");
        discover(node, report("gpu-operator", "8086"), report("kube-system", "8086"),
                report("node-feature-discovery", "8086"));
        assertThat(node.getGpu().getDiscovery()).isEqualTo("PENDING");
        discover(node, report("custom-nfd", "8086"));
        assertThat(node.getGpu()).isNull();
    }

    @Test
    void unverifiedOrConflictingReportsCannotDeclareAnAbsentGpu() {
        NodeDTO node = pending();
        GenericKubernetesResource mismatch = report("gpu-operator", "8086");
        mismatch.getMetadata().getLabels().put("nfd.node.kubernetes.io/node-name", "other");
        GenericKubernetesResource anonymous = report("kube-system", "8086");
        anonymous.getMetadata().getAnnotations().put("nfd.node.kubernetes.io/worker.version", " ");
        GenericKubernetesResource incomplete = report("node-feature-discovery", "invalid");
        for (GenericKubernetesResource report : List.of(mismatch, anonymous, incomplete)) {
            discover(node, report);
            assertThat(node.getGpu().getDiscovery()).isEqualTo("PENDING");
        }
        discover(node, report("gpu-operator", "8086"), report("kube-system", "10de"));
        assertThat(node.getGpu().getDiscovery()).isEqualTo("PENDING");
    }

    @Test
    void pciInventoryCannotExcludeWslGpuExposedThroughDxg() {
        NodeDTO kernel = pending();
        kernel.setKernelVersion("6.6.87.2-microsoft-standard-WSL2");
        NodeDTO manual = pending();
        manual.getLabels().put("platform.coding.com/gpu-discovery", "wsl-dxg-manual");
        for (NodeDTO node : List.of(kernel, manual)) {
            discover(node, report("gpu-operator", "1414"));
            assertThat(node.getGpu().getDiscovery()).isEqualTo("PENDING");
        }
    }

    private static NodeDTO pending() {
        NodeDTO node = new NodeDTO();
        node.setName("worker-1");
        node.setLabels(new HashMap<>(Map.of("feature.node.kubernetes.io/cpu-cpuid.AVX", "true")));
        node.setGpu(new NodeGpuDTO());
        node.getGpu().setDiscovery("PENDING");
        return node;
    }

    private static GenericKubernetesResource report(String namespace, String vendor) {
        return Serialization.unmarshal("""
                apiVersion: nfd.k8s-sigs.io/v1alpha1
                kind: NodeFeature
                metadata:
                  namespace: %s
                  name: worker-1
                  labels:
                    nfd.node.kubernetes.io/node-name: worker-1
                  annotations:
                    nfd.node.kubernetes.io/worker.version: v0.20.1
                spec:
                  features:
                    instances:
                      pci.device:
                        elements:
                        - attributes: {vendor: "8086", class: "0200"}
                        - attributes: {vendor: "%s", class: "0302"}
                """.formatted(namespace, vendor), GenericKubernetesResource.class);
    }

    private static void discover(NodeDTO node, GenericKubernetesResource... reports) {
        KubernetesClient client = mock(KubernetesClient.class);
        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> op = mock();
        AnyNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> all = mock();
        when(client.genericKubernetesResources(any(ResourceDefinitionContext.class))).thenReturn(op);
        when(op.inAnyNamespace()).thenReturn(all);
        GenericKubernetesResourceList list = new GenericKubernetesResourceList();
        list.setItems(List.of(reports));
        when(all.list()).thenReturn(list);
        NfdGpuDiscovery.complete(client, List.of(node));
    }
}
