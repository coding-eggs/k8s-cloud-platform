package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class GpuQuotaPodInventory {
    record LivePod(String uid, String name, boolean terminal, Map<String, Long> amounts) {}

    private final KubernetesClientFactory clients;

    String namespaceUid(String cluster, String namespace) {
        return namespaceUid(clients.getAdminClient(cluster), namespace);
    }

    private String namespaceUid(KubernetesClient client, String namespace) {
        var ns = client.namespaces().withName(namespace).get();
        if (ns == null) return null;
        String uid = ns.getMetadata().getUid();
        if (uid == null || uid.isBlank()) throw new IllegalStateException("无法核对命名空间 UID");
        return uid;
    }

    Map<String, LivePod> snapshot(String cluster, String namespace, String expectedUid) {
        return snapshot(cluster,namespace,expectedUid,Map.of());
    }

    Map<String, LivePod> snapshot(String cluster, String namespace, String expectedUid,
                                  Map<String,GpuQuotaLedger.Rule> recorded) {
        var client = clients.getAdminClient(cluster);
        if (!expectedUid.equals(namespaceUid(client, namespace))) throw new IllegalStateException("命名空间身份已变更");
        // An unset resourceVersion requests a consistent list. Do not use an informer or resourceVersion=0.
        var page = client.pods().inNamespace(namespace).list();
        if (page == null || page.getItems() == null || page.getMetadata() == null || page.getMetadata().getResourceVersion() == null
                || page.getMetadata().getResourceVersion().isBlank() || page.getMetadata().getContinue() != null
                && !page.getMetadata().getContinue().isBlank()) throw new IllegalStateException("Pod 列表不完整");
        Map<String, LivePod> pods = new LinkedHashMap<>();
        GpuQuotaRules classifier = null;
        for (var pod : page.getItems()) {
            var meta = pod.getMetadata();
            if (meta == null || meta.getUid() == null || meta.getUid().isBlank() || !namespace.equals(meta.getNamespace()))
                throw new IllegalStateException("Pod 身份不完整，无法核对用量");
            String phase = pod.getStatus() == null ? "" : pod.getStatus().getPhase();
            boolean terminal = "Succeeded".equals(phase) || "Failed".equals(phase);
            Map<String, Long> amounts = Map.of();
            if (!terminal) {
                if (classifier == null) classifier = GpuQuotaRules.observe(client);
                try {
                    var rule = recorded.get(meta.getUid());
                    amounts = rule == null ? classifier.classifyExisting(pod)
                            : classifier.recordedUsage(pod,rule.specId(),rule.resourceKey());
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("无法核对存量 Pod " + meta.getName() + " 的 GPU 规格：" + e.getMessage(), e);
                }
            }
            pods.put(meta.getUid(), new LivePod(meta.getUid(), meta.getName(), terminal, amounts));
        }
        if (!expectedUid.equals(namespaceUid(client, namespace))) throw new IllegalStateException("读取 Pod 期间命名空间身份已变更");
        return pods;
    }
}
