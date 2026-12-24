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

    public void checkNamespace(String clusterId, String namespace) {
        if (clusterId == null || clusterId.isBlank()) {
            throw invalid("请选择集群");
        }
        issuers.requireNoSigningKey(clients.getAdminClient(clusterId), namespace);
    }

    public void checkMembership(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw invalid("请选择租户");
        }
        // 已分配空间只允许集群 CA 例外，位置与签发入口共用同一配置。
        allocations.listByTenant(tenantId).stream()
                .filter(row -> issuers.clusterResourceNamespace().equals(row.getNamespace()))
                .map(row -> row.getClusterId()).distinct()
                .forEach(cluster -> checkNamespace(cluster, issuers.clusterResourceNamespace()));
    }
}
