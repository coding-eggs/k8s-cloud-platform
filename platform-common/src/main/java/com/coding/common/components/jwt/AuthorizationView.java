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
    /**
     * 创建可直接使用的授权视图，默认无需再通过平台角色解析委托权限。
     *
     * @param roles 当前用户的平台角色
     * @param permissions 当前授权范围内的权限码
     */
    public AuthorizationView(List<String> roles, List<String> permissions) {
        this(roles, permissions, false);
    }

    /**
     * 分别过滤角色和权限码中的空值、空白项，按首次出现的顺序去重。委托标记由调用方指定。
     *
     * @param platformRoles 平台角色列表
     * @param permissions 权限码列表
     * @param requiresDelegation 是否需要结合平台授权视图解析委托权限
     */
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
