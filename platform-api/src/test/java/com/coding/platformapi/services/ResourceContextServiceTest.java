package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.admin.ResourceContextDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证选定租户前后的资源查询范围。 */
class ResourceContextServiceTest {

    private final PlatformTenantMapper tenantMapper = mock(PlatformTenantMapper.class);
    private final K8sClusterMapper clusterMapper = mock(K8sClusterMapper.class);
    private final PlatformTenantNamespaceMapper allocationMapper = mock(PlatformTenantNamespaceMapper.class);
    private final AuthContext auth = mock(AuthContext.class);
    private final ResourceContextService svc =
            new ResourceContextService(tenantMapper, clusterMapper, allocationMapper, auth);

    private PlatformTenant tenant(String id, String name) {
        PlatformTenant t = new PlatformTenant();
        t.setId(id);
        t.setName(name);
        t.setStatus((byte) 1);
        return t;
    }

    private K8sCluster cluster(String id) {
        K8sCluster c = new K8sCluster();
        c.setClusterId(id);
        c.setClusterName(id + "-name");
        c.setEnabled(1);
        return c;
    }

    private PlatformTenantNamespace alloc(String tenantId, String clusterId, String ns) {
        PlatformTenantNamespace a = new PlatformTenantNamespace();
        a.setTenantId(tenantId);
        a.setClusterId(clusterId);
        a.setNamespace(ns);
        return a;
    }

    private void givenTwoTenants() {
        when(tenantMapper.listAll()).thenReturn(List.of(tenant("t1", "alpha"), tenant("t2", "beta")));
        when(clusterMapper.listAll()).thenReturn(List.of(cluster("c1")));
        when(allocationMapper.listAllActive()).thenReturn(List.of(
                alloc("t1", "c1", "ns-a"), alloc("t2", "c1", "ns-b")));
    }

    @Test
    void before_tenant_selection_an_ordinary_account_sees_no_resources() {
        assertThat(svc.build().getTenants()).isEmpty();
        verifyNoInteractions(tenantMapper, clusterMapper, allocationMapper);
    }

    @Test
    void platform_view_returns_all_active_tenants() {
        givenTwoTenants();
        when(auth.isPlatformSide()).thenReturn(true);
        ResourceContextDTO dto = svc.build();
        assertThat(dto.getTenants()).extracting(ResourceContextDTO.TenantNode::getTenantId)
                .containsExactly("t1", "t2");
    }

    @Test
    void tenant_hat_only_returns_own_tenant() {
        givenTwoTenants();
        when(auth.hatTenantId()).thenReturn("t2");
        when(allocationMapper.listActiveByTenant("t2")).thenReturn(List.of(alloc("t2", "c1", "ns-b")));
        ResourceContextDTO dto = svc.build();
        assertThat(dto.getTenants()).extracting(ResourceContextDTO.TenantNode::getTenantId)
                .containsExactly("t2");
        assertThat(dto.getTenants().get(0).getClusters().get(0).getNamespaces())
                .containsExactly("ns-b");
    }

    @Test
    void hat_for_tenant_without_allocations_yields_empty_tree() {
        givenTwoTenants();
        when(auth.hatTenantId()).thenReturn("t-none");
        assertThat(svc.build().getTenants()).isEmpty();
    }
}
