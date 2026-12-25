package com.coding.common.components.jwt;

import org.springframework.lang.Nullable;
import java.util.List;

/** 定义令牌身份对应的权限集合及授权视图解析方式。 */
@FunctionalInterface
public interface JwtPermissionResolver {
    /**
     * 按用户名和租户上下文解析权限码。
     *
     * @param username 用户名
     * @param tenantId 租户 ID
     * @return 权限码列表
     */
    List<String> resolve(String username, @Nullable String tenantId);

    default AuthorizationView view(String username, @Nullable String tenantId) {
        return new AuthorizationView(List.of(), resolve(username, tenantId));
    }

    static JwtPermissionResolver noop() {
        return (username, tenantId) -> List.of();
    }
}
