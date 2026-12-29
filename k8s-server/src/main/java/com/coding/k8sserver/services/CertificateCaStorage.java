package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.CaStorage;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserTenantMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 分配记录表示归属。只有管理员确认的、由平台代管的集群资源空间才可例外存放集群 CA。 */
@Component
@RequiredArgsConstructor
class CertificateCaStorage {
    private final PlatformTenantNamespaceMapper allocations;
    private final PlatformTenantMapper tenants;
    private final PlatformUserTenantMapper members;

    private final K8sClusterMapper clusters;

    void lockForCreation(String clusterId, String namespace) {
        // 先锁定集群再查询 CA 存储空间的分配，后续按分配情况检查成员。
        clusters.lockLifecycle(clusterId);
        List<PlatformTenantNamespace> rows = allocations.selectByClusterAndNs(clusterId, namespace);
        if (rows.size() == 1) {
            // 只有分配唯一时才能确定要锁定的租户，分配冲突由后续存储检查拒绝。
            members.lockTenant(rows.getFirst().getTenantId());
        }
    }

    /**
     * 检查证书签发所需的 CA 存储条件。
     *
     * @param client 访问目标集群的客户端
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    CaStorage inspect(KubernetesClient client, String clusterId, String namespace, boolean clusterIssuer) {
        CertificateRules.namespace(namespace);
        if (clusterId == null || clusterId.isBlank()) {
            throw invalid("请选择集群");
        }
        List<PlatformTenantNamespace> rows = allocations.selectByClusterAndNs(clusterId, namespace);
        if (rows.isEmpty()) {
            return new CaStorage(null, null, null);
        }
        if (!clusterIssuer) {
            return blocked("当前命名空间已分配租户，不能在此存放签发密钥。请改用集群签发者。");
        }
        if (rows.size() != 1) {
            return blocked("集群 CA 所在命名空间有多条分配记录，请先核对归属。");
        }
        PlatformTenantNamespace row = rows.getFirst();
        if (!"ACTIVE".equals(row.getLifecycle()) || row.getId() == null || row.getId().isBlank()
                || row.getTenantId() == null || row.getTenantId().isBlank()
                || row.getExpiresAt() != null && row.getExpiresAt() <= System.currentTimeMillis()) {
            return blocked("集群 CA 所在命名空间的分配已失效，请先核对分配状态。");
        }
        PlatformTenant tenant = tenants.selectByPrimaryKey(row.getTenantId());
        if (tenant == null || !Byte.valueOf((byte) 1).equals(tenant.getStatus())) {
            return blocked("集群 CA 所在命名空间的租户不存在或已停用。");
        }
        if (members.hasNonAdminMember(row.getTenantId())) {
            return blocked("该租户含非平台管理员成员。请将 CA 密钥保存在仅由平台管理的空间。");
        }
        Namespace current = client.namespaces().withName(namespace).get();
        if (current == null || current.getMetadata().getDeletionTimestamp() != null) {
            return blocked("集群 CA 所在命名空间不存在或正在删除。");
        }
        String uid = current.getMetadata().getUid();
        if (uid == null || uid.isBlank() || row.getNamespaceUid() != null && !uid.equals(row.getNamespaceUid())) {
            return blocked("集群 CA 所在命名空间的 UID 与分配记录不符，请先核对是否已重建。");
        }
        // 与租户签发策略一样，绑定本次分配和真实 Namespace，不依赖可改名的 default。
        // 该值用于检测变化，不是鉴权凭据。每次写入前都由服务端重新计算。
        String binding = String.join("/", clusterId, namespace, uid, row.getTenantId(), row.getId());
        return new CaStorage(tenant.getName(), binding, null);
    }

    private static CaStorage blocked(String message) {
        return new CaStorage(null, null, message);
    }
}
