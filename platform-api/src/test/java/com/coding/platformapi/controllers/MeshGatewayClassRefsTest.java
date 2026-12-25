package com.coding.platformapi.controllers;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.platformapi.services.MeshService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证网格使用的网关类引用。 */
class MeshGatewayClassRefsTest {
    @Test
    void requiresEitherPlatformViewOrAnActiveAllocationInRequestedCluster() {
        MeshService mesh = mock(MeshService.class);
        AuthContext auth = mock(AuthContext.class);
        PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
        MeshController endpoint = new MeshController(mesh, auth, tenants, null);
        assertThatThrownBy(() -> endpoint.gatewayClassRefs("c")).isInstanceOf(CloudPlatformException.class);
        when(auth.hatTenantId()).thenReturn("t");
        when(tenants.hasClusterAccess("t", "c")).thenReturn(true);
        assertThatThrownBy(() -> endpoint.gatewayClassRefs("other")).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(mesh);
        endpoint.gatewayClassRefs("c");
        when(auth.hatTenantId()).thenReturn(null);
        when(auth.isPlatformSide()).thenReturn(true);
        endpoint.gatewayClassRefs("c");
        verify(mesh, times(2)).gatewayClassRefs("c");
    }
}
