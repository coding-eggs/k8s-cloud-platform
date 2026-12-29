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

    /**
     * 构建当前身份的授权视图。默认实现只填入 {@code resolve} 返回的权限码，平台角色列表为空。
     *
     * @param username 待解析权限的用户名
     * @param tenantId 当前租户标识，可为 {@code null}
     * @return 当前上下文的授权视图，默认实现不要求委托授权
     */
    default AuthorizationView view(String username, @Nullable String tenantId) {
        return new AuthorizationView(List.of(), resolve(username, tenantId));
    }

    /**
     * 创建始终返回空权限集合的解析器。
     *
     * @return 不授予任何权限码的解析器
     */
    static JwtPermissionResolver noop() {
        return (username, tenantId) -> List.of();
    }
}
