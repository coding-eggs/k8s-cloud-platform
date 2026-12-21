package com.coding.common.components.jwt;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ComponentAuthorizationTest {
    @Test void checksEachStageAndNeverTrustsStaleRoles() {
        JwtDecoder decoder = mock();
        PermissionClosureService live = mock();
        var check = new ComponentAuthorization(decoder, live, "data");
        var jwt = Jwt.withTokenValue("old").header("alg","test").expiresAt(Instant.now().plusSeconds(60))
                .claim("data", Map.of("username","alice","platformRoles",List.of("admin"))).build();
        when(decoder.decode("old")).thenReturn(jwt);
        when(live.view("alice",null)).thenReturn(
                new AuthorizationView(List.of("admin"), List.of("platform:cluster:manage")),
                new AuthorizationView(List.of("operator"), List.of("platform:cluster:manage")), null);
        check.checkBearer("Bearer old", true);
        assertThatThrownBy(() -> check.checkBearer("Bearer old",true)).hasMessageContaining("无权");
        assertThatThrownBy(() -> check.checkBearer("Bearer old",false)).hasMessageContaining("无权");
    }
}
