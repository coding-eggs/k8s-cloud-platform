package com.coding.k8sserver.controllers.namespace;

import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.k8sserver.components.ExecutionIdentity;
import org.springframework.security.oauth2.jwt.Jwt;
import java.util.Map;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.CoreV1SecretOperations;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.BusinessCredentials;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证普通读取权限与显式查看凭据的权限区别。 */
class SecretRevealTest {
    private final KubernetesOperationsFactory factory = mock();
    private final ResourceAccessResolver access = mock();
    private final BusinessCredentials credentials = mock();
    private final PermissionClosureService permissions = mock();
    private final ExecutionIdentity identity = new ExecutionIdentity("data", permissions);
    private final SecretController controller = new SecretController(factory, access, credentials, identity);

    private void login(String code) {
        Jwt jwt = Jwt.withTokenValue("test").header("alg", "RS256").subject("user")
                .claim("data", Map.of("username", "user", "tenantInfo", Map.of("tenantId", "t"),
                        "permissions", List.of("tenant:secret:reveal"))).build();
        SecurityContextHolder.getContext().setAuthentication(identity.convert(jwt));
        when(permissions.view("user", "t")).thenReturn(new AuthorizationView(List.of(), List.of(code)));
        when(access.resolveNamespacedAccess("t", "c", "ns"))
                .thenReturn(new ResourceAccessResolver.AccessContext("t", false));
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void ordinaryPermissionsDoNotAllowReveal() {
        for (String verb : List.of("get", "list", "yaml", "update", "create")) {
            login("tenant:secret:" + verb);
            assertThatThrownBy(() -> controller.reveal("example", "t", "c", "ns"))
                    .isInstanceOf(CloudPlatformException.class);
        }
        verifyNoInteractions(factory);
    }

    @Test void revealIsBoundToAuthorizedNamespaceAndTenantClient() {
        login("tenant:secret:reveal");
        CoreV1SecretOperations ops = mock();
        when(factory.<SecretDTO>getNamespacedOperation(ResourceType.SECRET, "c", "t")).thenReturn(ops);
        when(credentials.namespaceScope("c", "t")).thenReturn(mock(BusinessCredentials.Scope.class));
        when(ops.withPolicy(any())).thenReturn(ops);
        SecretDTO dto = new SecretDTO();
        when(ops.reveal("ns", "example")).thenReturn(dto);
        assertThat(controller.reveal("example", "t", "c", "ns").getData()).isSameAs(dto);
        verify(access).resolveNamespacedAccess("t", "c", "ns");
        verify(factory, never()).getAdminNamespacedOperation(any(), any());
    }
}
