package com.coding.platformapi.services;

import com.coding.common.components.jwt.PermissionAuthorityNames;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.TokenUserInfo;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@RequiredArgsConstructor
class AppExecutionAuthorization {
    private final JwtDecoder decoder;
    private final AuthContext auth;
    private final PermissionClosureService permissions;
    private final PlatformTenantNamespaceMapper allocations;

    static final class Denied extends CloudPlatformException {
        Denied(String message) { super(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, message); }
    }

    @Value("${jwt.data-key:data}")
    private String dataKey = "data";

    interface Scope extends AutoCloseable {
        /** 结束当前发布授权上下文。 */
        @Override void close();
    }

    // 后台阶段没有请求过滤器。按当前权限恢复发起人的视图，退出时归还工作线程原来的上下文。
    Scope open(String bearer, PlatformApplication app) {
        Authentication identity = check(bearer, app);
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(identity);
        SecurityContextHolder.setContext(context);
        return () -> SecurityContextHolder.setContext(previous);
    }

    Authentication check(String bearer, PlatformApplication app) {
        try {
            if (bearer == null || !bearer.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw new Denied("发布凭据无效，请重新授权");
            }
            Jwt jwt = decoder.decode(bearer.substring(7).trim());
            if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())) {
                throw new Denied("发布凭据已过期，请重新授权");
            }
            AbstractAuthenticationToken identity =
                    new PlatformJwtAuthenticationConverter(dataKey, permissions).convert(jwt);
            TokenUserInfo user = auth.current(identity);
            String tenant = user == null || user.getTenantInfo() == null ? null : user.getTenantInfo().getTenantId();
            if (user == null || (user.getTenantInfo() != null && (!StringUtils.hasText(tenant) || !tenant.equals(app.getTenantId())))
                    || identity.getAuthorities().stream().noneMatch(a ->
                        PermissionAuthorityNames.perm("tenant:application:write").equals(a.getAuthority()))) {
                throw new Denied("当前账号已无权发布此应用");
            }
            // 分配 ID 和命名空间 UID 必须同时匹配，重新分配或同名重建后都不能沿用原发布授权。
            PlatformTenantNamespace allocation =
                    allocations.selectByTenantClusterNs(app.getTenantId(), app.getClusterId(), app.getNamespace());
            if (allocation == null || !StringUtils.hasText(app.getAllocationId()) || !StringUtils.hasText(app.getNamespaceUid())
                    || !app.getAllocationId().equals(allocation.getId()) || !app.getNamespaceUid().equals(allocation.getNamespaceUid())) {
                throw new Denied("应用原命名空间分配已失效或变更，请核对归属");
            }
            return identity;
        } catch (Denied denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw new Denied("无法确认发布凭据或授权，请重新登录后继续");
        }
    }
}
