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
        // 按集群和命名空间查询分配，校验需要时再读取实时 UID，避免同名重建导致误认。
        PlatformTenantNamespace row = NamespaceOwnership.verify(allocations.selectByClusterAndNs(cluster,namespace), null,
                () -> AuditTrail.verifying(() -> lifecycle.namespaceUid(cluster,namespace)));
        // 有分配时再从所属租户一侧核对记录，无法确认归属时拒绝访问。
        if (row != null && allocations.selectByTenantClusterNs(row.getTenantId(),cluster,namespace) == null) {
            throw NamespaceOwnership.mismatch();
        }
        // 只将已验证的空间归属写入审计范围，未分配空间不附加租户。
        AuditTrail.target(row == null ? null : row.getTenantId(),cluster,namespace);
        return row == null ? null : row.getTenantId();
    }

    void check(PlatformMiddlewareInstance m) {
        String cluster = m.getClusterId(), ns = m.getNamespace();
        String tenant = auth.hatTenantId();
        // 平台视图按空间分配和实时 UID 核对，租户视图按当前租户查询对应分配。
        PlatformTenantNamespace row = tenant == null
                ? NamespaceOwnership.verify(allocations.selectByClusterAndNs(cluster, ns), m.getTenantId(),
                    () -> AuditTrail.verifying(() -> lifecycle.namespaceUid(cluster, ns)))
                : allocations.selectByTenantClusterNs(tenant, cluster, ns);
        // 空间重新分配后名称可能不变，实例记录的租户和分配 ID 都必须与当前分配一致。
        if (row == null ? tenant != null || m.getTenantId() != null || m.getAllocationId() != null
                : !Objects.equals(row.getTenantId(),m.getTenantId()) || !row.getId().equals(m.getAllocationId())) {
            throw NamespaceOwnership.mismatch();
        }
        // 实例和当前分配一致后，再登记实际租户、集群和空间作为审计目标。
        AuditTrail.target(m.getTenantId(),cluster,ns);
    }
}
