package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.operations.core.DraInventory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8score.operations.core.GpuScheduling;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.fabric8.kubernetes.api.model.NodeList;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Bounded, per-client observations for read-only projections. No quota, Pod objects or secrets cached. */
@Component
public class GpuReadSnapshots {
    private record Scope(String cluster, KubernetesClient client) {}
    private final Cache<Scope,Snapshot> inventory = Caffeine.newBuilder()
            .maximumSize(64).expireAfterWrite(Duration.ofSeconds(10)).build();
    private final Cache<Scope,Map<String,Map<String,Long>>> usage = Caffeine.newBuilder()
            .maximumSize(64).expireAfterWrite(Duration.ofSeconds(3)).build();

    Snapshot catalog(String cluster, KubernetesClient client) {
        return inventory.get(new Scope(cluster, client), key -> fresh(key.client()));
    }

    Map<String,Map<String,Long>> allocated(String cluster, KubernetesClient client) {
        return usage.get(new Scope(cluster,client), key -> loadUsage(key.client()));
    }

    private static Map<String,Map<String,Long>> loadUsage(KubernetesClient client) {
        Map<String,Map<String,Long>> used = null;
        try {
            PodList all = client.pods().inAnyNamespace().list();
            if (all != null && all.getItems() != null && all.getMetadata() != null && hasText(all.getMetadata().getResourceVersion())
                    && !hasText(all.getMetadata().getContinue())) {
                used = GpuScheduling.allocated(all.getItems());
            }
        } catch (KubernetesClientException | ArithmeticException unavailable) {
            // Unknown usage is explicitly excluded, never interpreted as zero allocated cards.
        }
        return used;
    }

    record Snapshot(String at, List<NodeDTO> nodes, GpuQuotaRules rules) {}
    static Snapshot fresh(KubernetesClient client) {
        String at = Instant.now().toString();
        NodeList list = client.nodes().list();
        if (list == null || list.getItems() == null || list.getMetadata() == null || !hasText(list.getMetadata().getResourceVersion())
                || hasText(list.getMetadata().getContinue())) {
            throw new IllegalStateException("节点快照不完整，请刷新");
        }
        List<NodeDTO> nodes = list.getItems().stream().map(new CoreV1NodeConverter()::revert).toList();
        DraInventory.populate(client,nodes);
        return new Snapshot(at,nodes,GpuQuotaRules.from(nodes));
    }
    private static boolean hasText(String s) { return s != null && !s.isBlank(); }
}
