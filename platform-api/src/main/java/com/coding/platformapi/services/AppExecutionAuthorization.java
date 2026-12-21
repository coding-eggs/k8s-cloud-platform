package com.coding.platformapi.services;

import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.system.PlatformApplication;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@RequiredArgsConstructor
class AppExecutionAuthorization {
    private final JwtDecoder decoder;
    private final AuthContext auth;
    private final PermissionClosureService permissions;
    private final PlatformTenantNamespaceMapper allocations;

    static final class Denied extends com.coding.common.exception.CloudPlatformException {
        Denied(String message) { super(com.coding.common.exception.EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, message); }
    }

    void check(String bearer, PlatformApplication app) {
        try {
            if (bearer == null || !bearer.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw new Denied("发布凭据无效，请重新授权");
            }
            var jwt = decoder.decode(bearer.substring(7).trim());
            if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(java.time.Instant.now()))
                throw new Denied("发布凭据已过期，请重新授权");
            var user = auth.current(new JwtAuthenticationToken(jwt));
            String tenant = user == null || user.getTenantInfo() == null ? null : user.getTenantInfo().getTenantId();
            if (user == null || (user.getTenantInfo() != null && (!StringUtils.hasText(tenant) || !tenant.equals(app.getTenantId())))
                    || !permissions.permissions(user.getUsername(), tenant).contains("tenant:application:write")) {
                throw new Denied("当前账号已无权发布此应用");
            }
            var allocation = allocations.selectByTenantClusterNs(app.getTenantId(), app.getClusterId(), app.getNamespace());
            if (allocation == null || !StringUtils.hasText(app.getAllocationId()) || !StringUtils.hasText(app.getNamespaceUid())
                    || !app.getAllocationId().equals(allocation.getId()) || !app.getNamespaceUid().equals(allocation.getNamespaceUid())) {
                throw new Denied("应用原命名空间分配已失效或变更，请核对归属");
            }
        } catch (Denied denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw new Denied("无法确认发布凭据或授权，请重新登录后继续");
        }
    }
}
