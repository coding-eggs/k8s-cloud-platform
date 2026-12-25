package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.WorkerExpansion;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeStatus;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.time.Instant;
import java.util.List;

public final class WorkerExpansionObservation {
    private WorkerExpansionObservation() {}

    public static WorkerExpansion.Observation read(KubernetesClient client) {
        Namespace namespace = client.namespaces().withName("kube-system").get();
        if (namespace == null || namespace.getMetadata().getUid() == null) {
            throw new IllegalStateException("无法读取 kube-system UID");
        }
        List<WorkerExpansion.Observed> nodes =
                client.nodes().list().getItems().stream().map(WorkerExpansionObservation::project).toList();
        return new WorkerExpansion.Observation(namespace.getMetadata().getUid(), nodes);
    }

    static WorkerExpansion.Observed project(Node node) {
        ObjectMeta meta = node.getMetadata();
        NodeStatus status = node.getStatus();
        List<String> ips = status == null || status.getAddresses() == null ? List.of() :
                status.getAddresses().stream().filter(a -> "InternalIP".equals(a.getType()))
                        .map(a -> a.getAddress()).toList();
        boolean ready = status != null && status.getConditions() != null && status.getConditions().stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
        return new WorkerExpansion.Observed(meta.getName(), meta.getUid(), ips,
                Instant.parse(meta.getCreationTimestamp()).toEpochMilli(), ready);
    }
}
