package com.coding.platformapi.controllers;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.models.AppCopyRequest;
import com.coding.platformapi.services.AppCopyService;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** 验证应用复制请求的接口处理。 */
class ApplicationCopyControllerTest {
    private final AuthContext auth = mock(AuthContext.class);
    private final AppCopyService copy = mock(AppCopyService.class);
    private final ApplicationCopyController controller = new ApplicationCopyController(copy, auth);
    private final AppCopyRequest request = new AppCopyRequest("source", "forged-tenant", 3, "c", "ns", "new", "r");

    @Test
    void createGrantAloneDoesNotPermitReadingSourceSnapshot() {
        UsernamePasswordAuthenticationToken writer = UsernamePasswordAuthenticationToken.authenticated("alice", null,
                List.of(new SimpleGrantedAuthority("PERM:tenant:application:write")));
        assertThatThrownBy(() -> controller.create(request, writer))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("读取权限");
        verifyNoInteractions(copy);
    }

    @Test
    void tenantlessNonPlatformUserCannotChooseTenantInPayload() {
        UsernamePasswordAuthenticationToken user = UsernamePasswordAuthenticationToken.authenticated("alice", null,
                List.of(new SimpleGrantedAuthority("PERM:tenant:application:read"),
                        new SimpleGrantedAuthority("PERM:tenant:application:write")));
        assertThatThrownBy(() -> controller.create(request, user))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("租户");
        verifyNoInteractions(copy);
    }
}
