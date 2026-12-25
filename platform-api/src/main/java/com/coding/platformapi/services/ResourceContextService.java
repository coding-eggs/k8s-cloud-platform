package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.admin.ResourceContextDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 资源管理上下文级联（租户 → 集群 → 命名空间），全部来自平台 DB：
 * <ul>
 *   <li>租户：启用状态（status=1）</li>
 *   <li>集群：该租户有分配行、且集群启用</li>
 *   <li>命名空间：分配表 platform_tenant_namespace</li>
 * </ul>
 * 无任何 K8s 调用；没有分配的租户不出现在级联里（其资源无从操作）。
 *
 * <p>租户视图只输出当前租户，平台视图可跨租户。普通用户首次登录尚未选择租户时，
 * 可切换的租户由 /user/my-tenants 提供，此处不返回资源目录。
 */
@Service
@RequiredArgsConstructor
public class ResourceContextService {

    private final PlatformTenantMapper tenantMapper;
    private final K8sClusterMapper clusterMapper;
    private final PlatformTenantNamespaceMapper allocationMapper;
    private final AuthContext auth;

    /** 结合当前身份与资源范围构造操作上下文。 */
    public ResourceContextDTO build() {
        String hatTenantId = auth.hatTenantId();
        if (hatTenantId == null && !auth.isPlatformSide()) {
            return new ResourceContextDTO();
        }
        Map<String, K8sCluster> enabledClusters = clusterMapper.listAll().stream()
                .filter(c -> c.getEnabled() == 1)
                .collect(Collectors.toMap(K8sCluster::getClusterId, Function.identity()));

        // 平台视图读取全部有效分配，切换到租户视图后只列出该租户的分配。
        List<PlatformTenantNamespace> allocations = hatTenantId == null
                ? allocationMapper.listAllActive() : allocationMapper.listActiveByTenant(hatTenantId);

        ResourceContextDTO ctx = new ResourceContextDTO();
        for (PlatformTenant tenant : tenantMapper.listAll()) {
            if (tenant.getStatus() == null || tenant.getStatus() != 1) {
                continue; //停用租户不进入资源管理上下文
            }
            if (hatTenantId != null && !hatTenantId.equals(tenant.getId())) {
                continue; //帽态：仅本租户（边界由服务端守，前端不可见即不可选）
            }
            ResourceContextDTO.TenantNode tenantNode = new ResourceContextDTO.TenantNode();
            tenantNode.setTenantId(tenant.getId());
            tenantNode.setName(tenant.getName());
            tenantNode.setStatus(tenant.getStatus() == null ? null : tenant.getStatus().intValue());

            for (PlatformTenantNamespace allocation : allocations) {
                if (!tenant.getId().equals(allocation.getTenantId())) {
                    continue;
                }
                K8sCluster cluster = enabledClusters.get(allocation.getClusterId());
                if (cluster == null) {
                    continue; //集群已停用/不存在 → 该分配暂不可操作
                }
                ResourceContextDTO.ClusterNode clusterNode = tenantNode.getClusters().stream()
                        .filter(c -> c.getClusterId().equals(cluster.getClusterId()))
                        .findFirst()
                        .orElseGet(() -> {
                            ResourceContextDTO.ClusterNode node = new ResourceContextDTO.ClusterNode();
                            node.setClusterId(cluster.getClusterId());
                            node.setClusterName(cluster.getClusterName());
                            node.setIpStack(cluster.getIpStack() != null ? cluster.getIpStack().name() : null);
                            tenantNode.getClusters().add(node);
                            return node;
                        });
                clusterNode.getNamespaces().add(allocation.getNamespace());
            }

            if (!tenantNode.getClusters().isEmpty()) {
                ctx.getTenants().add(tenantNode);
            }
        }

        //排序保证展示稳定
        ctx.getTenants().forEach(t -> t.getClusters()
                .forEach(c -> c.getNamespaces().sort(String::compareTo)));
        return ctx;
    }

}
