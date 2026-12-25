package com.coding.platformapi.services;

import com.coding.common.components.jwt.AuthorizationView;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证执行期间权限和原分配关系的重新核对。 */
class AppExecutionAuthorizationTest {
    @Test void rechecksPermissionAndOriginalAllocationAtEveryStage() {
        JwtDecoder jwt = mock(JwtDecoder.class);
        AuthContext auth = new AuthContext(JsonMapper.builder().build(), "data");
        PermissionClosureService permissions = mock(PermissionClosureService.class);
        PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
        AppExecutionAuthorization checks = new AppExecutionAuthorization(jwt, auth, permissions, allocations);
        PlatformApplication app = new PlatformApplication();
        app.setTenantId("t");
        app.setClusterId("c");
        app.setNamespace("ns");
        app.setAllocationId("original");
        app.setNamespaceUid("uid");
        PlatformTenantNamespace allocation = new PlatformTenantNamespace();
        allocation.setId("original");
        allocation.setNamespaceUid("uid");
        when(allocations.selectByTenantClusterNs("t", "c", "ns")).thenReturn(allocation);
        when(jwt.decode("token")).thenReturn(Jwt.withTokenValue("token").header("alg","test").subject("u")
                .claim("data", Map.of("username", "u", "tenantInfo", Map.of("tenantId", "t")))
                .expiresAt(Instant.now().plusSeconds(60)).build());
        when(permissions.view("u","t")).thenReturn(new AuthorizationView(List.of(), List.of("tenant:application:write"), true));
        SecurityContext previous = SecurityContextHolder.getContext();
        assertThatThrownBy(() -> {
            try (AppExecutionAuthorization.Scope ignored = checks.open("Bearer token", app)) {
                assertThat(auth.hatTenantId()).isEqualTo("t");
                assertThat(auth.isPlatformSide()).isFalse();
                throw new IllegalStateException("stage failed");
            }
        }).hasMessage("stage failed");
        assertThat(SecurityContextHolder.getContext()).isSameAs(previous);
        allocation.setId("replacement");
        assertThatThrownBy(() -> checks.check("Bearer token", app)).hasMessageContaining("分配");
        allocation.setId("original");
        when(permissions.view("u","t")).thenReturn(new AuthorizationView(List.of(), List.of()));
        assertThatThrownBy(() -> checks.check("Bearer token", app)).hasMessageContaining("无权");
        assertThatThrownBy(() -> checks.check(null, app)).isInstanceOf(AppExecutionAuthorization.Denied.class);
    }
}
