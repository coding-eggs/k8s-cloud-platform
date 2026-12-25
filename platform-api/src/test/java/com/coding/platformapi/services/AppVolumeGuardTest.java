package com.coding.platformapi.services;

import com.coding.common.security.BusinessResourcePolicy;
import org.junit.jupiter.api.AfterEach;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import com.coding.common.exception.CloudPlatformException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        return new AppVolumeGuard();
    }

    @Test
    void allDirectVolumesRequireAdminInPlatformView() {
        for (String type : List.of("hostPath", "nfs", "csi")) {
            Map<String, Object> draft = Map.of("volumes", List.of(Map.of("name", "data", "type", type)));
            assertThatThrownBy(() -> guard(List.of()).assertAllowed(draft))
                    .hasMessageContaining("volumes[data]." + type);
            assertThatCode(() -> guard(List.of("admin")).assertAllowed(draft)).doesNotThrowAnyException();
        }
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
