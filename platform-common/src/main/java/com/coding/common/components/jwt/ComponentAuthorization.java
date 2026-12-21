package com.coding.common.components.jwt;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import java.time.Instant;
import java.util.Map;

@RequiredArgsConstructor
public final class ComponentAuthorization {
    private final JwtDecoder decoder;
    private final PermissionClosureService permissions;
    private final String dataKey;

    public void checkBearer(String bearer, boolean adminOnly) {
        if (bearer == null || !bearer.regionMatches(true, 0, "Bearer ", 0, 7))
            throw new IllegalStateException("缺少组件操作凭据");
        check(decoder.decode(bearer.substring(7).trim()), adminOnly);
    }

    public void checkCurrent(boolean adminOnly) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt))
            throw new IllegalStateException("缺少组件操作凭据");
        check(jwt, adminOnly);
    }

    private void check(Jwt jwt, boolean adminOnly) {
        if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())
                || !(jwt.getClaim(dataKey) instanceof Map<?, ?> data) || data.get("tenantInfo") != null
                || !(data.get("username") instanceof String user))
            throw new IllegalStateException("组件操作凭据已过期或当前视图无效");
        var view = permissions.view(user, null);
        if (view == null || view.platformRoles().isEmpty() || adminOnly && !view.platformRoles().contains("admin")
                || !view.permissions().contains("platform:cluster:manage"))
            throw new IllegalStateException("当前账号已无权管理集群组件，已停止后续操作");
    }
}
