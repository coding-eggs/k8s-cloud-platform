package com.coding.platformapi.services;

import com.coding.common.audit.AuditTrail;
import com.coding.common.security.AuthContext;
import com.coding.common.security.NamespaceOwnership;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 按分配记录确定中间件的归属并检查当前操作范围。 */
@Component
@RequiredArgsConstructor
public class MiddlewareOwnership {
    private final PlatformTenantNamespaceMapper allocations;
    private final K8sLifecycleClient lifecycle;
    private final AuthContext auth;

    String owner(String cluster, String namespace) {
        PlatformTenantNamespace row = NamespaceOwnership.verify(allocations.selectByClusterAndNs(cluster,namespace), null,
                () -> AuditTrail.verifying(() -> lifecycle.namespaceUid(cluster,namespace)));
        if (row != null && allocations.selectByTenantClusterNs(row.getTenantId(),cluster,namespace) == null) {
            throw NamespaceOwnership.mismatch();
        }
        AuditTrail.target(row == null ? null : row.getTenantId(),cluster,namespace);
        return row == null ? null : row.getTenantId();
    }

    void check(PlatformMiddlewareInstance m) {
        String cluster = m.getClusterId(), ns = m.getNamespace();
        String tenant = auth.hatTenantId();
        PlatformTenantNamespace row = tenant == null
                ? NamespaceOwnership.verify(allocations.selectByClusterAndNs(cluster, ns), m.getTenantId(),
                    () -> AuditTrail.verifying(() -> lifecycle.namespaceUid(cluster, ns)))
                : allocations.selectByTenantClusterNs(tenant, cluster, ns);
        // 空间重新分配后名称可能不变，实例记录的租户和分配 ID 都必须与当前分配一致。
        if (row == null ? tenant != null || m.getTenantId() != null || m.getAllocationId() != null
                : !Objects.equals(row.getTenantId(),m.getTenantId()) || !row.getId().equals(m.getAllocationId())) {
            throw NamespaceOwnership.mismatch();
        }
        AuditTrail.target(m.getTenantId(),cluster,ns);
    }
}
