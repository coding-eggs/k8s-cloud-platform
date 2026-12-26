package com.coding.platformapi.controllers;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sMeshClient;
import com.coding.platformapi.services.ClusterCapabilityService;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.ComponentInstallService;
import com.coding.platformapi.services.GatewayFeatureGuard;
import com.coding.platformapi.services.MeshService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 网关类引用入口授权后才能查询集群能力与候选项。 */
class MeshGatewayClassRefsTest {
    @Test
    void requiresEitherPlatformViewOrAnActiveAllocationInRequestedCluster() {
        K8sMeshClient client = mock(K8sMeshClient.class);
        GatewayFeatureGuard guard = mock(GatewayFeatureGuard.class);
        AuthContext auth = mock(AuthContext.class);
        PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
        MeshService mesh = new MeshService(client, mock(ClusterComponentService.class),
                mock(ClusterCapabilityService.class), mock(ComponentInstallService.class),
                mock(K8sComponentClient.class), guard, auth, tenants);
        MeshController endpoint = new MeshController(mesh, null);

        assertDenied(endpoint, "c");
        when(auth.hatTenantId()).thenReturn("t");
        when(tenants.hasClusterAccess("t", "c")).thenReturn(true);
        assertDenied(endpoint, "other");
        verifyNoInteractions(guard, client);

        List<GatewayClassDTO> refs = List.of(new GatewayClassDTO());
        when(client.gatewayClassRefs("c")).thenReturn(refs);
        assertThat(endpoint.gatewayClassRefs("c").getData()).isEqualTo(refs);
        when(auth.hatTenantId()).thenReturn(null);
        when(auth.isPlatformSide()).thenReturn(true);
        assertThat(endpoint.gatewayClassRefs("c").getData()).isEqualTo(refs);
        verify(client, times(2)).gatewayClassRefs("c");
    }

    private static void assertDenied(MeshController endpoint, String clusterId) {
        assertThatThrownBy(() -> endpoint.gatewayClassRefs(clusterId))
                .isInstanceOfSatisfying(CloudPlatformException.class, ex ->
                        assertThat(ex.getCode()).isEqualTo(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE.getCode()));
    }
}
