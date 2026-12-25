package com.coding.common.components.jwt;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import java.time.Instant;
import java.util.Map;

/** 对传入的 Bearer 令牌或当前身份执行组件权限检查。 */
@RequiredArgsConstructor
public final class ComponentAuthorization {
    /** May be shown in operation history. Never include the token or decoder diagnostics. */
    public static final class Denied extends IllegalStateException {
        public Denied(String reason) { super(reason); }
    }

    private final JwtDecoder decoder;
    private final PermissionClosureService permissions;
    private final String dataKey;

    /** 校验传入的令牌及组件操作所需的权限。 */
    public void checkBearer(String bearer, boolean adminOnly) {
        if (bearer == null || !bearer.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new Denied("缺少组件操作凭据");
        }
        try {
            check(decoder.decode(bearer.substring(7).trim()), adminOnly);
        } catch (JwtException e) {
            throw new Denied("组件操作凭据已过期或无法验证");
        }
    }

    /** 核对当前身份是否具备组件操作权限。 */
    public void checkCurrent(boolean adminOnly) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw new Denied("缺少组件操作凭据");
        }
        check(jwt, adminOnly);
    }

    private void check(Jwt jwt, boolean adminOnly) {
        // 组件操作要求尚未过期的平台身份，带租户上下文的令牌不能在这里放行。
        if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())
                || !(jwt.getClaim(dataKey) instanceof Map<?, ?> data) || data.get("tenantInfo") != null
                || !(data.get("username") instanceof String user)) {
            throw new Denied("组件操作凭据已过期或当前视图无效");
        }
        AuthorizationView view = permissions.view(user, null);
        if (view == null || view.platformRoles().isEmpty() || adminOnly && !view.platformRoles().contains("admin")
                || !view.permissions().contains("platform:cluster:manage")) {
            throw new Denied("当前账号已无权管理集群组件");
        }
    }
}
