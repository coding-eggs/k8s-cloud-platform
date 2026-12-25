package com.coding.k8sserver.configs;

import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.k8sserver.components.ExecutionIdentity;
import com.coding.k8sserver.components.PodExecWebSocketHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证普通请求的执行身份边界。 */
class ExecutionIdentityTest {
    private final PermissionClosureService permissions = mock();
    private final ExecutionIdentity identity = new ExecutionIdentity("data", permissions);

    private Jwt jwt(Map<String, ?> data) {
        return Jwt.withTokenValue("test").header("alg", "RS256").subject("user").claim("data", data).build();
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void normalRequestsOnlyCarryExecutionIdentity() {
        HashMap<String, Object> data = new HashMap<String, Object>();
        data.put("username", "user");
        data.put("permissions", List.of("tenant:secret:reveal"));
        assertThat(identity.convert(jwt(data)).getAuthorities()).isEmpty();
        data.put("platformRoles", List.of("admin"));
        assertThat(identity.convert(jwt(data)).getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("PLATFORM_SCOPE", "PLATFORM:admin");
        data.put("tenantInfo", Map.of("tenantId", "movie"));
        assertThat(identity.convert(jwt(data)).getAuthorities()).isEmpty();
        verifyNoInteractions(permissions);
    }

    @Test void invalidIdentityCannotFallBackToPlatform() {
        assertThatThrownBy(() -> identity.convert(jwt(Map.of("platformRoles", List.of("admin")))))
                .isInstanceOf(InvalidBearerTokenException.class);
        for (Object invalid : List.of("movie", Map.of(), Map.of("tenantId", " "))) {
            assertThatThrownBy(() -> identity.convert(jwt(Map.of("username", "user", "platformRoles",
                    List.of("admin"), "tenantInfo", invalid)))).isInstanceOf(InvalidBearerTokenException.class);
        }
        verifyNoInteractions(permissions);
    }

    @Test void terminalHandshakeRetainsDelegationAndRejectsRevocation() {
        JwtAuthenticationToken auth =
                identity.convert(jwt(Map.of("username", "user", "tenantInfo", Map.of("tenantId", "movie"))));
        SecurityContextHolder.getContext().setAuthentication(auth);
        PodTerminalRoute route = PodTerminalRoute.TENANT;
        WebSocketConfig.SecurityContextHandshakeInterceptor handshake =
                new WebSocketConfig.SecurityContextHandshakeInterceptor(route, identity);
        ServerHttpResponse response = mock();
        HashMap<String, Object> attrs = new HashMap<String, Object>();
        when(permissions.view("user", "movie"))
                .thenReturn(new AuthorizationView(List.of(), List.of(route.permission()), true))
                .thenReturn(new AuthorizationView(List.of(), List.of()))
                .thenReturn(null);
        assertThat(handshake.beforeHandshake(null, response, null, attrs)).isTrue();
        Authentication current = (Authentication) attrs.get(PodExecWebSocketHandler.ATTR_AUTH);
        assertThat(current.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .contains("DELEGATED_VIEW").doesNotContain("PLATFORM_SCOPE");
        attrs.clear();
        assertThat(handshake.beforeHandshake(null, response, null, attrs)).isFalse();
        assertThat(handshake.beforeHandshake(null, response, null, attrs)).isFalse();
        assertThat(attrs).isEmpty();
        verify(response, times(2)).setStatusCode(HttpStatus.FORBIDDEN);
    }
}
