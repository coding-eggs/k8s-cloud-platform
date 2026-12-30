package com.coding.common.security;

import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.models.auth.PlatformUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;

/** 复核挂载、Service 对外暴露和控制面调度的操作人，不改变资源归属或集群凭据。 */
public final class RestrictedResourceAccess {
    private static final String ADMIN = "admin";
    private final PlatformUserMapper users;
    private final PlatformUserRoleMapper roles;
    private final String dataKey;

    public RestrictedResourceAccess(PlatformUserMapper users, PlatformUserRoleMapper roles,
                                    @Value("${jwt.data-key:data}") String dataKey) {
        this.users = users;
        this.roles = roles;
        this.dataKey = dataKey;
    }

    /**
     * 平台视图使用原有平台授权。进入租户后只为受限配置复核当前账号，不向租户身份追加任何平台权限。
     *
     * @return 当前操作人具备平台管理员资格时返回 true
     */
    public boolean canManage() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        if (auth.getPrincipal() instanceof Jwt jwt) {
            if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())) {
                return false;
            }
            // 只取当前阶段已验签的身份，不能使用创建人、旧角色列表或表单返回的资格标记。
            if (jwt.getClaim(dataKey) instanceof Map<?, ?> data && data.get("tenantInfo") != null) {
                return tenantOperatorIsAdmin(data);
            }
        }
        Collection<? extends GrantedAuthority> authorities = auth.getAuthorities();
        return authorities.stream().anyMatch(a -> PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY.equals(a.getAuthority()))
                && authorities.stream().anyMatch(a -> (PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX + ADMIN).equals(a.getAuthority()));
    }

    private boolean tenantOperatorIsAdmin(Map<?, ?> data) {
        if (!(data.get("tenantInfo") instanceof Map<?, ?> tenant)
                || !(tenant.get("tenantId") instanceof String tenantId) || !StringUtils.hasText(tenantId)
                || !(data.get("username") instanceof String username) || !StringUtils.hasText(username)) {
            return false;
        }
        // 预览、异步发布和实际下发分别查询，构建期间的撤权必须在后续操作生效。
        PlatformUser user = users.selectByUsername(username);
        if (user == null || !Byte.valueOf((byte) 1).equals(user.getStatus())) {
            return false;
        }
        // 角色查询只返回未删除、启用且属于平台域的角色。
        return roles.selectRoleCodesByUser(user.getId()).contains(ADMIN);
    }
}
