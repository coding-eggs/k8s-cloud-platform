package com.coding.common.components.jwt;

import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.mapper.auth.PlatformUserTenantRoleMapper;
import com.coding.data.models.auth.PlatformUser;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.Nullable;
import org.springframework.util.StringUtils;

import java.util.List;

/** Resolve one view. A non-member can use only explicitly granted tenant operations in an enabled tenant. */
@RequiredArgsConstructor
public class PermissionClosureService implements JwtPermissionResolver {

    private final PlatformUserMapper userMapper;
    private final PlatformUserRoleMapper userRoleMapper;
    private final PlatformUserTenantRoleMapper userTenantRoleMapper;
    private final PlatformPermissionMapper permissionMapper;

    /**
     * 读取当前身份对应的授权视图。
     *
     * @param tenantId 租户标识
     */
    @Override
    public AuthorizationView view(String username, @Nullable String tenantId) {
        AuthorizationView direct = directView(username, tenantId);
        if (direct == null || !direct.requiresDelegation()) {
            return direct;
        }
        return enabledTenant(tenantId) ? AuthorizationView.delegated(directView(username, null)) : null;
    }

    boolean enabledTenant(String tenantId) {
        return userTenantRoleMapper.enabledTenant(tenantId);
    }

    /** 汇总用户在当前范围内的直接授权信息。 */
    AuthorizationView directView(String username, @Nullable String tenantId) {
        if (!StringUtils.hasText(username)) {
            return null;
        }
        PlatformUser user = userMapper.selectByUsername(username);
        if (user == null || !Byte.valueOf((byte) 1).equals(user.getStatus())) {
            return null;
        }
        String id = user.getId();
        if (tenantId != null) {
            if (!StringUtils.hasText(tenantId)) {
                return null;
            }
            if (!userTenantRoleMapper.activeMember(id, tenantId)) {
                return new AuthorizationView(List.of(), List.of(), true);
            }
            return new AuthorizationView(List.of(), AuthorizationView.tenantCodes(
                    codesOf(userTenantRoleMapper.selectRoleIdsByUserAndTenant(id, tenantId))));
        }
        List<String> roles = userRoleMapper.selectRoleCodesByUser(id);
        return new AuthorizationView(roles, roles.isEmpty() ? List.of() : codesOf(userRoleMapper.selectRoleIdsByUser(id)));
    }

    /**
     * 解析当前身份的权限集合。
     *
     * @param tenantId 租户标识
     */
    @Override
    public List<String> resolve(String username, @Nullable String tenantId) {
        return permissions(username, tenantId);
    }

    /**
     * 查询授权范围内的权限。
     *
     * @param tenantId 租户标识
     */
    public List<String> permissions(String username, @Nullable String tenantId) {
        AuthorizationView current = view(username, tenantId);
        return current == null ? List.of() : current.permissions();
    }

    private List<String> codesOf(List<String> roleIds) {
        return roleIds == null || roleIds.isEmpty() ? List.of()
                : permissionMapper.selectPermissionCodesByRoleIds(roleIds);
    }
}
