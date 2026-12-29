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
import lombok.extern.slf4j.Slf4j;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Bounded, per-client observations for read-only projections. No quota, Pod objects or secrets cached. */
@Slf4j
@Component
public class GpuReadSnapshots {
    /**
     * 用集群及对应客户端区分观测范围。
     *
     * @param cluster 集群标识
     * @param client 访问集群的客户端
     */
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
            // 只从带资源版本且没有后续分页的结果统计已分配量，避免部分列表低估占用。
            if (all != null && all.getItems() != null && all.getMetadata() != null && hasText(all.getMetadata().getResourceVersion())
                    && !hasText(all.getMetadata().getContinue())) {
                used = GpuScheduling.allocated(all.getItems());
            }
        } catch (KubernetesClientException | ArithmeticException unavailable) {
            // 占用量保持未知，不将其解释为零。记录失败类别，避免记录 Pod 清单和原始响应。
            log.warn("读取 GPU 已分配量失败，异常类型 {}", unavailable.getClass().getSimpleName());
        }
        return used;
    }

    /**
     * 同一观测时刻的节点列表和配额规则。
     *
     * @param at 快照采集时间
     * @param nodes 节点观测结果
     * @param rules 根据节点生成的 GPU 配额规则
     */
    record Snapshot(String at, List<NodeDTO> nodes, GpuQuotaRules rules) {}
    static Snapshot fresh(KubernetesClient client) {
        String at = Instant.now().toString();
        NodeList list = client.nodes().list();
        // 预览要求完整且带版本的节点快照，不能用未读取的分页推断可用容量。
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
