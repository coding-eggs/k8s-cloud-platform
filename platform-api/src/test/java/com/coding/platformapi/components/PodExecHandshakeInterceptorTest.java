package com.coding.platformapi.components;

import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.components.PodExecHandshakeInterceptor.Target;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证进入容器前的握手授权范围。 */
class PodExecHandshakeInterceptorTest {
    private final PermissionClosureService permissions = mock(PermissionClosureService.class);
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final K8sClusterMapper clusters = mock();
    private final PodExecHandshakeInterceptor auth = new PodExecHandshakeInterceptor(mock(AuthContext.class),
            permissions, allocations, clusters);

    private Target target(PodTerminalRoute route, String tenant) {
        K8sCluster cluster = new K8sCluster();
        cluster.setEnabled(1);
        when(clusters.selectConnectionState("cluster")).thenReturn(cluster);
        return new Target(route, "user", tenant, "cluster", "ns", "pod", "app", "exec", Instant.now().plusSeconds(60), "allocation", "ns-uid");
    }

    @Test void tenantNeedsExecAndCurrentAllocationEvenAfterConnecting() {
        Target t = target(PodTerminalRoute.TENANT, "t");
        when(permissions.view("user", "t")).thenReturn(new AuthorizationView(List.of(), List.of("tenant:pod:read")));
        assertThat(auth.allowed(t)).isFalse();
        when(permissions.view("user", "t")).thenReturn(new AuthorizationView(List.of(), List.of(t.route().permission())));
        PlatformTenantNamespace ns = new PlatformTenantNamespace();
        ns.setId("allocation");
        ns.setNamespaceUid("ns-uid");
        when(allocations.selectByTenantClusterNs("t", "cluster", "ns")).thenReturn(ns);
        HashMap<PodExecHandshakeInterceptor.Identity, AuthorizationView> round =
                new HashMap<PodExecHandshakeInterceptor.Identity, AuthorizationView>();
        assertThat(auth.allowed(t, round)).isTrue();
        ns.setNamespaceUid("recreated");
        assertThat(auth.allowed(t, round)).isFalse();
        ns.setNamespaceUid("ns-uid");
        ns.setId("new");
        assertThat(auth.allowed(t, round)).isFalse();
        verify(permissions, times(2)).view("user", "t");
    }

    @Test void clusterNeedsBothLiveAdministratorRoleAndExec() {
        Target t = target(PodTerminalRoute.CLUSTER, null);
        assertThat(auth.allowed(t)).isFalse();
        when(permissions.view("user", null)).thenReturn(
                new AuthorizationView(List.of("admin"), List.of(t.route().permission())),
                new AuthorizationView(List.of("readonly"), List.of(t.route().permission())));
        assertThat(auth.allowed(t)).isTrue();
        assertThat(auth.allowed(t)).isFalse();
        verifyNoInteractions(allocations);
    }
}
