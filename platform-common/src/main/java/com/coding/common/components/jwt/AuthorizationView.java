package com.coding.common.components.jwt;

import java.util.List;

/**
 * A non-member marker never contains grants. Resolve it against the current platform view before use.
 *
 * @param platformRoles 平台角色
 * @param permissions 权限集合
 * @param requiresDelegation 是否需要委托授权
 */
public record AuthorizationView(List<String> platformRoles, List<String> permissions, boolean requiresDelegation) {
    public AuthorizationView(List<String> roles, List<String> permissions) {
        this(roles, permissions, false);
    }

    public AuthorizationView {
        platformRoles = platformRoles.stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
        permissions = permissions.stream().filter(s -> s != null && !s.isBlank()).distinct().toList();
    }

    static AuthorizationView delegated(AuthorizationView platform) {
        if (platform == null || platform.platformRoles().isEmpty()) {
            return null;
        }
        return new AuthorizationView(List.of(), tenantCodes(platform.permissions()), true);
    }

    static List<String> tenantCodes(List<String> codes) {
        return codes.stream().filter(code -> code.startsWith("tenant:")).toList();
    }
}
