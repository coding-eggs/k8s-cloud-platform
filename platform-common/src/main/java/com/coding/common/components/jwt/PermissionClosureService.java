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
        // 非成员只能在租户启用时，从具备平台角色的授权视图中取得租户权限。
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
                // 将非成员标记为需要检查代管资格，交给调用方继续结合平台授权判断。
                return new AuthorizationView(List.of(), List.of(), true);
            }
            // 成员只汇总该租户下的角色权限，并过滤掉非 tenant: 前缀的权限码。
            return new AuthorizationView(List.of(), AuthorizationView.tenantCodes(
                    codesOf(userTenantRoleMapper.selectRoleIdsByUserAndTenant(id, tenantId))));
        }
        List<String> roles = userRoleMapper.selectRoleCodesByUser(id);
        // 平台视图保留角色编码，存在角色时再按角色 ID 汇总权限码。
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
     * @param username 用于查询用户及其授权关系的登录名
     * @param tenantId 租户范围的标识，传 {@code null} 表示平台范围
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
