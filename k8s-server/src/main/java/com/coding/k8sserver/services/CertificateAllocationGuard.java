package com.coding.k8sserver.services;

import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 只在扩大命名空间访问范围前查询目标集群，不为成员列表或普通授权发起集群扫描。 */
@Service
@RequiredArgsConstructor
public class CertificateAllocationGuard {
    private final CertificateIssuers issuers;
    private final PlatformTenantNamespaceMapper allocations;
    private final KubernetesClientFactory clients;

    /**
     * 检查目标空间是否存在阻止分配的 CA 签发密钥引用。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void checkNamespace(String clusterId, String namespace) {
        if (clusterId == null || clusterId.isBlank()) {
            throw invalid("请选择集群");
        }
        // 用管理端客户端检查签发密钥引用，检查范围由 cert-manager 的资源声明确定。
        issuers.requireNoSigningKey(clients.getAdminClient(clusterId), namespace);
    }

    /**
     * 变更成员关系前，复查租户已分配的集群资源空间中是否存在 CA 签发密钥引用。
     *
     * @param tenantId 租户标识
     */
    public void checkMembership(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw invalid("请选择租户");
        }
        // 仅复查分配到集群资源命名空间的集群，同一集群只查一次。
        allocations.listByTenant(tenantId).stream()
                .filter(row -> issuers.clusterResourceNamespace().equals(row.getNamespace()))
                .map(row -> row.getClusterId()).distinct()
                .forEach(cluster -> checkNamespace(cluster, issuers.clusterResourceNamespace()));
    }
}
