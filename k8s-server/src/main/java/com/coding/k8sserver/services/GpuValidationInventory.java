package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.gpu.GpuValidationGroups;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.operations.core.CoreV1NodeOperations;
import com.coding.k8score.operations.core.GpuRuntimeInventory;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class GpuValidationInventory {
    private record Scope(String cluster, KubernetesClient client) {}
    private final Cache<Scope,List<GpuValidationGroups.Group>> recent = Caffeine.newBuilder()
            .maximumSize(128).expireAfterWrite(Duration.ofMinutes(2)).build();

    List<GpuValidationGroups.Group> recent(String clusterId, KubernetesClient client) {
        List<GpuValidationGroups.Group> snapshot = recent.getIfPresent(new Scope(clusterId,client));
        return snapshot == null ? List.of() : snapshot;
    }

    public List<GpuValidationGroups.Group> current(String clusterId, KubernetesClient client) {
        CoreV1NodeOperations operations = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
        List<NodeDTO> nodes = operations.list(null, null);
        List<GpuValidationGroups.Group> groups = List.of();
        if (nodes.stream().anyMatch(n -> n.getGpu() != null && !n.getGpu().getResources().isEmpty())) {
            GpuOperatorPreflightDTO observation = GpuRuntimeInventory.observe(client, clusterId, nodes);
            groups = GpuValidationGroups.build(clusterId, nodes, observation);
        }
        recent.put(new Scope(clusterId,client), groups);
        return groups;
    }
}
