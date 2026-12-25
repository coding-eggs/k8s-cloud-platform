package com.coding.k8sserver.services;

import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Query;
import com.coding.data.mapper.auth.*;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证证书操作的访问身份及作用域。 */
class CertificateAccessTest {
    private static final Query QUERY = new Query("cluster", "app");
    private static final String READ = "tenant:certificate:read";
    private static final String WRITE = "tenant:certificate:manage";
    private static final String ADMIN = "platform:cluster:manage";
    private final KubernetesClientFactory clients = mock();
    private final KubernetesClient client = mock(RETURNS_DEEP_STUBS);
    private final PlatformTenantMapper tenants = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final K8sClusterMapper clusters = mock();
    private final PlatformUserMapper users = mock();
    private final PlatformUserRoleMapper roles = mock();
    private final PlatformUserTenantRoleMapper tenantRoles = mock();
    private final PlatformPermissionMapper rights = mock();
    private final PlatformTenantNamespace allocation = new PlatformTenantNamespace();
    private final PlatformUser user = new PlatformUser();
    private final CertificateAccess access = new CertificateAccess(clients,
            new ResourceAccessResolver(tenants, clusters, JsonMapper.builder().build(), allocations, clients),
            allocations, users, roles, tenantRoles, rights);

    @BeforeEach void setup() {
        SecurityContextHolder.clearContext();
        user.setId("uid");
        user.setStatus((byte) 1);
        when(users.selectByUsername("alice")).thenReturn(user);
        when(clusters.selectByPrimaryKey("cluster")).thenReturn(new K8sCluster());
        when(clients.getAdminClient("cluster")).thenReturn(client);
        Resource<Namespace> ns = mock();
        when(client.namespaces().withName("app")).thenReturn(ns);
        when(ns.get()).thenReturn(new NamespaceBuilder().withNewMetadata().withUid("ns-uid")
                .withName("app").endMetadata().build());
    }

    @AfterEach void tearDown() { SecurityContextHolder.clearContext(); }

    private void authenticate(String tenant, String... platformRoles) {
        LinkedHashMap<String, Object> data = new LinkedHashMap<String,Object>();
        data.put("username", "alice");
        data.put("platformRoles", List.of(platformRoles));
        // 模拟带旧权限的历史 JWT，管理操作须重新计算当前有效权限。
        data.put("permissions", List.of(READ, WRITE, ADMIN));
        if (tenant != null) {
            data.put("tenantInfo", Map.of("tenantId", tenant));
        }
        Jwt jwt = Jwt.withTokenValue("test").subject("subject").header("alg", "none").claim("data", data).build();
        when(roles.selectRoleCodesByUser("uid")).thenReturn(List.of(platformRoles));
        JwtPermissionResolver resolver = mock(JwtPermissionResolver.class);
        when(resolver.view("alice",tenant)).thenReturn(new AuthorizationView(
                List.of(platformRoles), List.of()));
        SecurityContextHolder.getContext().setAuthentication(
                new PlatformJwtAuthenticationConverter("data", resolver).convert(jwt));
    }

    private void tenant(String... permissions) {
        when(tenantRoles.activeMember("uid", "t1")).thenReturn(true);
        authenticate("t1");
        allocation.setId("allocation");
        allocation.setTenantId("t1");
        allocation.setNamespaceUid("ns-uid");
        allocation.setLifecycle("ACTIVE");
        when(tenants.hasNamespaceAccess("t1", "cluster", "app")).thenReturn(true);
        when(allocations.selectByClusterAndNs("cluster", "app")).thenReturn(List.of(allocation));
        when(tenantRoles.selectRoleIdsByUserAndTenant("uid", "t1")).thenReturn(List.of("tenant-role"));
        when(rights.selectPermissionCodesByRoleIds(List.of("tenant-role"))).thenReturn(List.of(permissions));
    }

    private void denied(boolean tenant, boolean write) {
        assertThatThrownBy(() -> access.resolve(QUERY, tenant, write)).isInstanceOf(CloudPlatformException.class);
    }

    @Test void anonymousAndDisabledAccountsCannotReachTheCluster() {
        denied(false, false);
        denied(true, true);
        tenant(READ, WRITE);
        user.setStatus((byte) 0);
        denied(true, false);
        verifyNoInteractions(clients);
    }

    @Test void tenantNeedsCurrentReadOrManagePermissionForEachOperation() {
        tenant(READ);
        denied(true, true);
        denied(false, false);
        verifyNoInteractions(clients);
        assertThat(access.resolve(QUERY, true, false)).isEqualTo(
                new CertificateAccess.Scope(client, "cluster", "app", "ns-uid", "allocation", "t1"));
        when(rights.selectPermissionCodesByRoleIds(List.of("tenant-role"))).thenReturn(List.of(WRITE));
        denied(true, false);
        assertThat(access.resolve(QUERY, true, true).tenant()).isTrue();
    }

    @Test void mountsRequireSecretReadAndUseTheSignedTenantsServiceAccount() {
        ManagedTlsCertificate.MountQuery request = new ManagedTlsCertificate.MountQuery("cluster","app","t1");
        tenant(READ);
        assertThatThrownBy(() -> access.mounts(request)).isInstanceOf(CloudPlatformException.class);
        tenant("tenant:secret:list");
        assertThatThrownBy(() -> access.mounts(new ManagedTlsCertificate.MountQuery(
                "cluster","app","t2"))).isInstanceOf(CloudPlatformException.class);
        KubernetesClient scoped = mock(KubernetesClient.class);
        when(clients.getTenantClient("cluster","t1")).thenReturn(scoped);
        assertThat(access.reader(access.mounts(request))).isSameAs(scoped);
    }

    @Test void readingCertificateMetadataAloneDoesNotGrantWorkloadInventory() {
        ManagedTlsCertificate.UsageQuery query = new ManagedTlsCertificate.UsageQuery("cluster","app","cert");
        tenant(READ);
        assertThatThrownBy(() -> access.resolve(query, true, false)).isInstanceOf(CloudPlatformException.class);
        tenant(READ,"tenant:workload:list","tenant:pod:list");
        assertThat(access.resolve(query, true, false).tenantId()).isEqualTo("t1");
    }

    @Test void tenantAllocationMustBeActiveUnexpiredAndUnique() {
        tenant(WRITE);
        allocation.setExpiresAt(System.currentTimeMillis() - 1);
        denied(true, true);
        allocation.setExpiresAt(null);
        allocation.setLifecycle("RELEASING");
        denied(true, true);
        allocation.setLifecycle("ACTIVE");
        when(allocations.selectByClusterAndNs("cluster", "app")).thenReturn(List.of(allocation, allocation));
        denied(true, true);
        verifyNoInteractions(clients);
    }

    @Test void tenantCannotReuseAnotherTenantsAllocationOrSwitchNamespaces() {
        tenant(READ);
        allocation.setTenantId("t2");
        denied(true, false);
        assertThatThrownBy(() -> access.resolve(new Query("cluster", "different"), true, false))
                .isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(clients);
    }

    @Test void recreatedNamespaceCannotInheritThePreviousAllocation() {
        tenant(WRITE);
        allocation.setNamespaceUid("previous-uid");
        assertThatThrownBy(() -> access.resolve(QUERY, true, true)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("命名空间已重建");
    }

    @Test void platformRoleAndLiveAdminPermissionAreBothMandatory() {
        authenticate(null, "admin");
        denied(false, true);
        when(roles.selectRoleIdsByUser("uid")).thenReturn(List.of("platform-role"));
        when(rights.selectPermissionCodesByRoleIds(List.of("platform-role"))).thenReturn(List.of(ADMIN));
        authenticate(null, "operator");
        denied(false, false);
        verifyNoInteractions(clients);
        authenticate(null, "admin");
        assertThat(access.resolve(QUERY, false, true)).isEqualTo(
                new CertificateAccess.Scope(client, "cluster", "app", "ns-uid", null, null));
        verifyNoInteractions(tenantRoles);
    }

    @Test void platformAdminInTenantViewUsesOnlyTenantRights() {
        tenant(READ, WRITE, ADMIN);
        authenticate("t1", "admin");
        assertThat(access.resolve(QUERY, true, true).tenant()).isTrue();
        denied(false, true);
    }
}
