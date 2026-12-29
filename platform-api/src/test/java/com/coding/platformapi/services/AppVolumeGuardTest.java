package com.coding.platformapi.services;

import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.security.AppHostPathAccess;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.models.auth.PlatformUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.junit.jupiter.api.AfterEach;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import com.coding.common.exception.CloudPlatformException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证应用直接引用卷时的权限要求。 */
class AppVolumeGuardTest {

    private static final Map<String, Object> HOST_PATH = Map.of("volumes", List.of(
            Map.of("name", "h", "type", "hostPath", "source", "/var/log", "mountPath", "/hostlog")));

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static AppVolumeGuard guard(List<String> platformRoles) {
        SecurityContextHolder.clearContext();
        if (platformRoles != null) {
            ArrayList<SimpleGrantedAuthority> roles = new ArrayList<SimpleGrantedAuthority>();
            roles.add(new SimpleGrantedAuthority("PLATFORM_SCOPE"));
            platformRoles.forEach(role -> roles.add(new SimpleGrantedAuthority("PLATFORM:" + role)));
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("user", null, roles));
        }
        return new AppVolumeGuard(mock(AppHostPathAccess.class));
    }

    @Test
    void platformViewRequiresAdminForAllDirectVolumes() {
        for (String type : List.of("hostPath", "nfs", "csi")) {
            Map<String, Object> draft = Map.of("volumes", List.of(Map.of("name", "data", "type", type)));
            assertThatThrownBy(() -> guard(List.of()).assertAllowed(draft))
                    .hasMessageContaining("volumes[data]." + type);
            assertThatCode(() -> guard(List.of("admin")).assertAllowed(draft)).doesNotThrowAnyException();
        }
    }

    @Test
    void tenantViewChecksCurrentPlatformRoleOnlyForApplicationHostPaths() {
        PlatformUserMapper users = mock();
        PlatformUserRoleMapper roles = mock();
        PlatformUser user = new PlatformUser();
        user.setId("uid");
        user.setStatus((byte) 1);
        when(users.selectByUsername("operator")).thenReturn(user);
        when(roles.selectRoleCodesByUser("uid")).thenReturn(List.of("admin"), List.of("auditor"));
        // 令牌里的用户名与 subject 不同，角色和表单展示标记均不能替代服务端复核。
        Jwt token = Jwt.withTokenValue("test").header("alg", "test").subject("not-the-actor")
                .expiresAt(Instant.now().plusSeconds(120))
                .claim("data", Map.of("username", "operator", "tenantInfo", Map.of("tenantId", "tenant"),
                        "platformRoles", List.of("admin"), "canUseAppHostPath", true)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(token, List.of()));
        AppVolumeGuard guard = new AppVolumeGuard(new AppHostPathAccess(users, roles, "data"));
        // 同一操作的多个宿主机卷共用一次角色查询，其他卷仍执行原校验。
        Map<String, Object> volume = Map.of("name", "media", "type", "hostPath");
        guard.assertAllowed(Map.of("volumes", List.of(volume, Map.of("name", "backup", "type", "hostPath"))));
        verify(roles).selectRoleCodesByUser("uid");
        for (String type : List.of("nfs", "csi")) {
            assertThatThrownBy(() -> guard.assertAllowed(Map.of("volumes", List.of(Map.of("name", "x", "type", type)))))
                    .hasMessageContaining("volumes[x]." + type);
        }
        // 撤销 admin 后原租户令牌不能再挂载，平台视图专属能力也不会授予该令牌。
        assertThatThrownBy(() -> guard.assertAllowed(HOST_PATH)).hasMessageContaining("hostPath");
        assertThatThrownBy(() -> BusinessResourcePolicy.checkExposure("LoadBalancer", List.of()))
                .hasMessageContaining("LoadBalancer");
    }

    @Test
    void tenantSavingHostPathIsRejected() {
        assertThatThrownBy(() -> guard(List.of("tenant-owner")).assertAllowed(HOST_PATH))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("只允许平台管理员");
        // 没有身份（未认证 / claim 缺失）同样按非管理员处理
        assertThatThrownBy(() -> guard(null).assertAllowed(HOST_PATH))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void adminMayUseHostPath() {
        assertThatCode(() -> guard(List.of("admin")).assertAllowed(HOST_PATH)).doesNotThrowAnyException();
    }

    @Test
    void nonHostPathVolumesNeedNoAdmin() {
        Map<String, Object> pvc = Map.of("volumes", List.of(
                Map.of("name", "d", "type", "pvc", "source", "my-pvc", "mountPath", "/mnt")));
        assertThatCode(() -> guard(null).assertAllowed(pvc)).doesNotThrowAnyException();
        assertThatCode(() -> guard(List.of("tenant-owner")).assertAllowed(Map.of())).doesNotThrowAnyException();
    }

    @Test void externalAddressesRequireBothPlatformScopeAndAdminRole() {
        for (String role : List.of("operator", "tenant-owner")) {
            guard(List.of(role));
            assertThatThrownBy(() -> BusinessResourcePolicy.checkExposure("LoadBalancer", null)).hasMessageContaining("LoadBalancer");
            assertThatThrownBy(() -> BusinessResourcePolicy.checkExposure("ClusterIP", List.of("192.0.2.1"))).hasMessageContaining("externalIPs");
            BusinessResourcePolicy.checkExposure("NodePort", List.of());
        }
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("user", null,
                List.of(new SimpleGrantedAuthority("PLATFORM:admin"))));
        assertThatThrownBy(() -> BusinessResourcePolicy.checkExposure("LoadBalancer", null)).hasMessageContaining("LoadBalancer");
        guard(List.of("admin"));
        BusinessResourcePolicy.checkExposure("LoadBalancer", List.of("192.0.2.1"));
    }
}
