package com.coding.k8sserver.components;

import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.k8sserver.components.ResourceAccessResolver.AccessContext;
import com.coding.k8sserver.controllers.cluster.NamespaceMembershipCheckController;
import com.coding.k8sserver.services.CertificateAllocationGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 平台视图校验归属。选中租户时按有效分配使用对应 SA。 */
class ResourceAccessResolverTest {

    private final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    private final K8sClusterMapper clusters = mock(K8sClusterMapper.class);
    private final com.coding.data.mapper.auth.PlatformTenantNamespaceMapper allocations = mock();
    private final com.coding.k8score.factory.KubernetesClientFactory clients = mock(org.mockito.Mockito.RETURNS_DEEP_STUBS);
    private final ResourceAccessResolver resolver =
            new ResourceAccessResolver(tenants, clusters, JsonMapper.builder().build(), allocations, clients);

    @BeforeEach
    void aRegisteredCluster() {
        when(clusters.selectByPrimaryKey(anyString())).thenReturn(new K8sCluster());
    }

    // ---------- 造身份 ----------

    /** 平台侧 token（有 PLATFORM_SCOPE）；hat 为 null = 平台视图 */
    private JwtAuthenticationToken platformToken(String hatTenantId) {
        return token(hatTenantId, true);
    }

    /** 纯租户 token（无 PLATFORM_SCOPE） */
    private JwtAuthenticationToken tenantToken(String tenantId) {
        return token(tenantId, false);
    }

    private JwtAuthenticationToken token(String tenantId, boolean platformSide) {
        Map<String, Object> data = tenantId == null
                ? Map.of("platformRoles", List.of("admin"))
                : Map.of("tenantInfo", Map.of("tenantId", tenantId), "platformRoles", List.of());
        Jwt jwt = Jwt.withTokenValue("t")
                .header("alg", "none")
                .claim("data", data)
                .build();
        return platformSide
                ? new JwtAuthenticationToken(jwt, List.of(
                        new SimpleGrantedAuthority(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY)))
                : new JwtAuthenticationToken(jwt, List.of());
    }

    @Test
    void webhookWritesRequireTheAdminRoleInAdditionToPlatformScope() {
        try {
            var context = SecurityContextHolder.getContext();
            context.setAuthentication(tenantToken("t1"));
            assertThatThrownBy(() -> resolver.assertClusterAdmin("c1")).isInstanceOf(CloudPlatformException.class);
            var platform = platformToken(null);
            context.setAuthentication(platform);
            assertThatThrownBy(() -> resolver.assertClusterAdmin("c1")).isInstanceOf(CloudPlatformException.class);
            context.setAuthentication(new JwtAuthenticationToken(platform.getToken(), List.of(
                    new SimpleGrantedAuthority(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY),
                    new SimpleGrantedAuthority(PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX + "admin"))));
            resolver.assertClusterAdmin("c1");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void tenantNeedsAnExplicitClusterOptInWhilePlatformIdentityRetainsAccess() {
        when(clusters.selectAllowTenantControlPlaneScheduling("enabled")).thenReturn(true);
        try {
            SecurityContextHolder.getContext().setAuthentication(tenantToken("t1"));
            assertThat(resolver.allowsControlPlaneScheduling("default")).isFalse();
            assertThat(resolver.allowsControlPlaneScheduling("enabled")).isTrue();
            SecurityContextHolder.getContext().setAuthentication(platformToken("t1"));
            assertThat(resolver.allowsControlPlaneScheduling("default")).isFalse();
            SecurityContextHolder.getContext().setAuthentication(platformToken(null));
            assertThat(resolver.allowsControlPlaneScheduling("admin")).isTrue();
            verify(clusters, never()).selectAllowTenantControlPlaneScheduling("admin");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void firstMemberPreflightIsScopedToTheSelectedTenantAndStillChecksSigningKeys() {
        var checks = mock(CertificateAllocationGuard.class);
        var controller = new NamespaceMembershipCheckController(resolver, checks);
        assertThat(AccessBoundaryAware.boundaryOf(controller)).isEqualTo(AccessBoundary.TENANT);
        try {
            var context = SecurityContextHolder.getContext();
            context.setAuthentication(tenantToken("t1"));
            controller.checkCaMembership("t1");
            verify(checks).checkMembership("t1");
            context.setAuthentication(platformToken("t1"));
            assertThatThrownBy(() -> controller.checkCaMembership("t2")).isInstanceOf(CloudPlatformException.class);
            context.setAuthentication(tenantToken(null));
            assertThatThrownBy(() -> controller.checkCaMembership("t2")).isInstanceOf(CloudPlatformException.class);
            verify(checks, never()).checkMembership("t2");

            context.setAuthentication(platformToken(null));
            controller.checkCaMembership("t2");
            verify(checks).checkMembership("t2");
            context.setAuthentication(tenantToken("t1"));
            org.mockito.Mockito.doThrow(new IllegalStateException("CA")).when(checks).checkMembership("t1");
            assertThatThrownBy(() -> controller.checkCaMembership("t1")).hasMessage("CA");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void selectedTenantAlwaysUsesItsOwnAllocationAndServiceAccount() {
        when(tenants.hasNamespaceAccess("t1","c1","ns-a")).thenReturn(true);
        var auth = platformToken("t1");
        var ctx = resolver.resolveNamespacedAccess(auth, null, "c1", "ns-a");
        assertThat(ctx.adminMode()).isFalse();
        assertThat(ctx.tenantId()).isEqualTo("t1");
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth, "t2", "c1", "ns-a"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth, null, "c1", "other"))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test void unassignedRequiresNoClaimedTenant() {
        assertThat(resolver.resolveNamespacedAccess(platformToken(null), null, "c1","demo").tenantId()).isNull();
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(platformToken(null),"t9","c1","demo"))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test void platformVerifiesDatabaseOwnershipAndLiveUid() {
        var a = new com.coding.data.models.auth.PlatformTenantNamespace();
        a.setTenantId("t1");
        a.setId("a");
        a.setNamespaceUid("uid");
        when(allocations.selectByClusterAndNs("c1","demo")).thenReturn(List.of(a));
        var live = new io.fabric8.kubernetes.api.model.NamespaceBuilder().withNewMetadata().withUid("uid").endMetadata().build();
        io.fabric8.kubernetes.client.dsl.Resource<io.fabric8.kubernetes.api.model.Namespace> ns = mock();
        when(clients.getAdminClient("c1").namespaces().withName("demo")).thenReturn(ns);
        when(ns.get()).thenReturn(live);
        var auth = platformToken(null);
        assertThat(resolver.resolveNamespacedAccess(auth,null,"c1","demo")).isEqualTo(new AccessContext("t1",true));
        assertThat(resolver.resolveNamespacedAccess(auth,"t1","c1","demo").tenantId()).isEqualTo("t1");
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth,"t2","c1","demo")).isInstanceOf(CloudPlatformException.class);
        live.getMetadata().setUid("other");
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth,null,"c1","demo")).isInstanceOf(CloudPlatformException.class);
        when(allocations.selectByClusterAndNs("c1","demo")).thenReturn(List.of(a,a));
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth,null,"c1","demo")).isInstanceOf(CloudPlatformException.class);
        when(allocations.selectByClusterAndNs("c1","demo")).thenThrow(new IllegalStateException("db"));
        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth,null,"c1","demo")).hasMessage("db");
    }

    @Test
    void aTenantStillNeedsAnAllocationRow() {
        when(tenants.hasNamespaceAccess("t1", "c1", "ns-a")).thenReturn(false);
        JwtAuthenticationToken auth = tenantToken("t1");

        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth, null, "c1", "ns-a"))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void aTenantWithAnAllocationUsesTheTenantClient() {
        when(tenants.hasNamespaceAccess("t1", "c1", "ns-a")).thenReturn(true);

        AccessContext ctx = resolver.resolveNamespacedAccess(tenantToken("t1"), null, "c1", "ns-a");

        assertThat(ctx.adminMode()).isFalse();
        assertThat(ctx.tenantId()).isEqualTo("t1");
    }

    @Test
    void aTenantCannotClaimToBeSomeoneElse() {
        JwtAuthenticationToken auth = tenantToken("t1");

        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth, "t2", "c1", "ns-a"))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void aTokenWithNeitherPlatformSideNorTenantIsRejected() {
        JwtAuthenticationToken auth = tenantToken(null);

        assertThatThrownBy(() -> resolver.resolveNamespacedAccess(auth, "t1", "c1", "ns-a"))
                .isInstanceOf(CloudPlatformException.class);
    }
}
