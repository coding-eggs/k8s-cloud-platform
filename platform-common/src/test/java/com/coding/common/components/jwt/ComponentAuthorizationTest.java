package com.coding.common.components.jwt;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证令牌过期时组件操作的失败处理。 */
class ComponentAuthorizationTest {
    @Test void anExpiredBearerHasASafeCancellationReason() {
        JwtDecoder decoder = mock();
        PermissionClosureService live = mock();
        ComponentAuthorization check = new ComponentAuthorization(decoder, live, "data");
        when(decoder.decode("expired")).thenThrow(new JwtException("decoder details"));
        assertThatThrownBy(() -> check.checkBearer("Bearer expired", false))
                .isInstanceOf(ComponentAuthorization.Denied.class)
                .hasMessageContaining("已过期").hasMessageNotContaining("decoder details");
        verifyNoInteractions(live);
    }

    @Test void checksEachStageAndNeverTrustsStaleRoles() {
        JwtDecoder decoder = mock();
        PermissionClosureService live = mock();
        ComponentAuthorization check = new ComponentAuthorization(decoder, live, "data");
        Jwt jwt = Jwt.withTokenValue("old").header("alg","test").expiresAt(Instant.now().plusSeconds(60))
                .claim("data", Map.of("username","alice","platformRoles",List.of("admin"))).build();
        when(decoder.decode("old")).thenReturn(jwt);
        when(live.view("alice",null)).thenReturn(
                new AuthorizationView(List.of("admin"), List.of("platform:cluster:manage")),
                new AuthorizationView(List.of("operator"), List.of("platform:cluster:manage")), null);
        check.checkBearer("Bearer old", true);
        assertThatThrownBy(() -> check.checkBearer("Bearer old",true)).isInstanceOf(ComponentAuthorization.Denied.class).hasMessageContaining("无权");
        assertThatThrownBy(() -> check.checkBearer("Bearer old",false)).hasMessageContaining("无权");
    }
}
