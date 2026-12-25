package com.coding.k8sserver.services;

import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.LinkedHashMap;
import com.coding.common.security.NamespaceOwnership;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Slf4j
@RequiredArgsConstructor
public class NamespaceAllocationLabels {
    private final PlatformTenantNamespaceMapper allocations;
    private final KubernetesClientFactory clients;
    private final TransactionTemplate transaction;

    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        Thread.startVirtualThread(() -> {
            try {
                for (var row : allocations.listAllActive()) {
                    try {
                        transaction.executeWithoutResult(tx -> {
                            var locked = allocations.lock(row.getId());
                            if (locked != null && "ACTIVE".equals(locked.getLifecycle())) {
                                ensure(row.getId());
                            }
                        });
                    } catch (Exception e) {
                        log.warn("未同步空间分配标签 allocation={} reason={}",row.getId(),e.getMessage());
                    }
                }
            } catch (Exception e) { log.warn("无法读取存量空间分配，跳过本次标签同步",e); }
        });
    }

    public void ensure(String id) {
        if (id == null || id.isBlank()) {
            throw NamespaceOwnership.mismatch();
        }
        var row = allocations.selectByPrimaryKey(id);
        if (row == null || !id.equals(row.getId())
                || !("ACTIVE".equals(row.getLifecycle()) || "ALLOCATING".equals(row.getLifecycle()))) {
            throw NamespaceOwnership.mismatch();
        }
        var matches = allocations.selectByClusterAndNs(row.getClusterId(), row.getNamespace());
        if (matches == null || matches.size() != 1 || !id.equals(matches.getFirst().getId())) {
            throw NamespaceOwnership.mismatch();
        }
        var client = clients.getAdminClient(row.getClusterId());
        var ns = client.namespaces().withName(row.getNamespace()).get();
        if (ns == null || ns.getMetadata().getDeletionTimestamp() != null || row.getNamespaceUid() == null || row.getNamespaceUid().isBlank()
                || !row.getNamespaceUid().equals(ns.getMetadata().getUid())) {
            throw NamespaceOwnership.mismatch();
        }
        ensureVerified(client, ns, id);
    }

    /** 分配和恢复流程已核对空间 UID 与唯一归属。更新时再用 resourceVersion 防止并发替换。 */
    static void ensureVerified(KubernetesClient client, Namespace ns, String id) {
        var meta = ns.getMetadata();
        var old = meta.getLabels() == null ? null : meta.getLabels().get(NamespaceOwnership.LABEL);
        var request = meta.getAnnotations() == null ? null : meta.getAnnotations().get("platform.coding/namespace-request");
        if (request != null && !id.equals(request)) {
            throw NamespaceOwnership.mismatch();
        }
        if (id.equals(old)) {
            return;
        }
        if (old != null || meta.getResourceVersion() == null) {
            throw NamespaceOwnership.mismatch();
        }
        var updated = new LinkedHashMap<String, String>();
        if (meta.getLabels() != null) {
            updated.putAll(meta.getLabels());
        }
        updated.put(NamespaceOwnership.LABEL, id);
        meta.setLabels(updated);
        client.resource(ns).lockResourceVersion(meta.getResourceVersion()).update();
    }
}
