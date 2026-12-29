package com.coding.common.security;

import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.models.auth.PlatformUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.Map;

/** 仅为应用挂载宿主机目录复核切入租户的管理员，不向租户身份授予平台权限。 */
public final class AppHostPathAccess {
    private final PlatformUserMapper users;
    private final PlatformUserRoleMapper roles;
    private final String dataKey;

    public AppHostPathAccess(PlatformUserMapper users, PlatformUserRoleMapper roles,
                             @Value("${jwt.data-key:data}") String dataKey) {
        this.users = users;
        this.roles = roles;
        this.dataKey = dataKey;
    }

    /**
     * 应用归属和发布权限由调用方校验。此处只检查本次操作人的平台角色。
     *
     * @return 已认证的租户身份属于当前启用的平台管理员时返回 true
     */
    public boolean adminInTenantView() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        // 流水线和手动发布都从本阶段已验签的令牌取用户名，不能采用应用创建人或表单中的标记。
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)
                || jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())
                || !(jwt.getClaim(dataKey) instanceof Map<?, ?> data)
                || !(data.get("tenantInfo") instanceof Map<?, ?> tenant)
                || !(tenant.get("tenantId") instanceof String tenantId) || !StringUtils.hasText(tenantId)
                || !(data.get("username") instanceof String username) || !StringUtils.hasText(username)) {
            return false;
        }
        // 下发时重新读取账号及有效平台角色，构建期间撤权后不得凭旧令牌继续使用宿主机目录。
        PlatformUser user = users.selectByUsername(username);
        if (user == null || !Byte.valueOf((byte) 1).equals(user.getStatus())) {
            return false;
        }
        // 角色查询只返回未删除、启用且属于平台域的角色。
        return roles.selectRoleCodesByUser(user.getId()).contains("admin");
    }
}
