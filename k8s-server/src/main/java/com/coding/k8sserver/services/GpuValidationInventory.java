package com.coding.k8sserver.services;

import com.coding.common.models.k8s.gpu.GpuValidationGroups;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.operations.core.CoreV1NodeOperations;
import com.coding.k8score.operations.core.GpuOperatorPreflight;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class GpuValidationInventory {
    public List<GpuValidationGroups.Group> current(String clusterId, KubernetesClient client) {
        var operations = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
        var nodes = operations.list(null, null);
        if (nodes.stream().noneMatch(n -> n.getGpu() != null && !n.getGpu().getResources().isEmpty()))
            return List.of();
        var observation = new GpuOperatorPreflight(client, operations).inspect(clusterId, nodes);
        return GpuValidationGroups.build(clusterId, nodes, observation);
    }
}
