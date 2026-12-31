package com.coding.k8sserver.services;

import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.LinkedHashMap;
import java.util.List;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.security.NamespaceOwnership;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 为命名空间补齐分配记录对应的归属标签。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class NamespaceAllocationLabels {
    private final PlatformTenantNamespaceMapper allocations;
    private final KubernetesClientFactory clients;
    private final TransactionTemplate transaction;

    /** 为已有分配记录补齐命名空间归属标签。 */
    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        Thread.startVirtualThread(() -> {
            try {
                for (PlatformTenantNamespace row : allocations.listAllActive()) {
                    // 每条分配独立提交，单条失败不阻断其他空间的同步。
                    backfillAllocation(row);
                }
            } catch (Exception e) {
                log.warn("无法读取存量空间分配，跳过本次标签同步", FailureDiagnostics.diagnostic(e));
            }
        });
    }

    /** 在同一事务内加锁并复核生命周期，只给仍生效的分配补标签。 */
    private void backfillAllocation(PlatformTenantNamespace row) {
        try {
            transaction.executeWithoutResult(tx -> {
                PlatformTenantNamespace locked = allocations.lock(row.getId());
                if (locked != null && "ACTIVE".equals(locked.getLifecycle())) {
                    ensure(row.getId());
                }
            });
        } catch (Exception e) {
            log.warn("未同步空间分配标签，allocation={}", row.getId(), FailureDiagnostics.diagnostic(e));
        }
    }

    /** 核对目标命名空间上的分配标识。 */
    public void ensure(String id) {
        if (id == null || id.isBlank()) {
            throw NamespaceOwnership.mismatch();
        }
        PlatformTenantNamespace row = allocations.selectByPrimaryKey(id);
        if (row == null || !id.equals(row.getId())
                || !("ACTIVE".equals(row.getLifecycle()) || "ALLOCATING".equals(row.getLifecycle()))) {
            throw NamespaceOwnership.mismatch();
        }
        List<PlatformTenantNamespace> matches =
                allocations.selectByClusterAndNs(row.getClusterId(), row.getNamespace());
        if (matches == null || matches.size() != 1 || !id.equals(matches.getFirst().getId())) {
            throw NamespaceOwnership.mismatch();
        }
        KubernetesClient client = clients.getAdminClient(row.getClusterId());
        Namespace ns = client.namespaces().withName(row.getNamespace()).get();
        if (ns == null || ns.getMetadata().getDeletionTimestamp() != null || row.getNamespaceUid() == null || row.getNamespaceUid().isBlank()
                || !row.getNamespaceUid().equals(ns.getMetadata().getUid())) {
            throw NamespaceOwnership.mismatch();
        }
        ensureVerified(client, ns, id);
    }

    /** 分配和恢复流程已核对空间 UID 与唯一归属。更新时再用 resourceVersion 防止并发替换。 */
    static void ensureVerified(KubernetesClient client, Namespace ns, String id) {
        ObjectMeta meta = ns.getMetadata();
        String old = meta.getLabels() == null ? null : meta.getLabels().get(NamespaceOwnership.LABEL);
        String request =
                meta.getAnnotations() == null ? null : meta.getAnnotations().get("platform.coding/namespace-request");
        if (request != null && !id.equals(request)) {
            throw NamespaceOwnership.mismatch();
        }
        if (id.equals(old)) {
            return;
        }
        if (old != null || meta.getResourceVersion() == null) {
            throw NamespaceOwnership.mismatch();
        }
        LinkedHashMap<String, String> updated = new LinkedHashMap<String, String>();
        if (meta.getLabels() != null) {
            updated.putAll(meta.getLabels());
        }
        updated.put(NamespaceOwnership.LABEL, id);
        meta.setLabels(updated);
        client.resource(ns).lockResourceVersion(meta.getResourceVersion()).update();
    }
}
