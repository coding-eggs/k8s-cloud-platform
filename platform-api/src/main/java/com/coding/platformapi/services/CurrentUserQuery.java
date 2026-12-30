package com.coding.platformapi.services;

import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.common.security.AuthContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** Current permissions and switchable views. Platform roles do not imply tenant membership. */
@Service
@RequiredArgsConstructor
public class CurrentUserQuery {

    private static final String PLATFORM_ADMIN_ROLE = "admin";

    private final AuthContext auth;
    private final PlatformUserMapper userMapper;
    private final PlatformTenantMapper tenantMapper;
    private final JwtPermissionResolver permissionResolver;

    private final PlatformUserRoleMapper platformRoles;

    /**
     * 读取当前视图的权限和业务表单的受限配置展示条件。
     *
     * @return 当前用户信息，租户视图仅返回租户权限
     * @throws CloudPlatformException 缺少登录身份时抛出
     */
    public TokenUserInfo me() {
        TokenUserInfo t = currentOrThrow();
        // 按令牌中的租户范围解析权限，平台视图复用本次解析得到的角色。
        AuthorizationView view = permissionResolver.view(t.getUsername(), hatTenantId(t));
        t.setPermissions(view == null ? List.of() : view.permissions());
        List<String> roles = view == null ? List.of() : view.platformRoles();
        if (t.getTenantInfo() != null) {
            // 租户视图只用平台角色判断切换入口和受限配置选项，不把平台权限写回租户身份。
            PlatformUser user = userMapper.selectByUsername(t.getUsername());
            // 复用同一次平台角色查询，避免把任意能切回平台的用户都视为管理员。
            roles = user != null && Byte.valueOf((byte) 1).equals(user.getStatus())
                    ? platformRoles.selectRoleCodesByUser(user.getId()) : List.of();
            t.setCanSwitchToPlatform(!roles.isEmpty());
        }
        boolean canManage = view != null && roles.contains(PLATFORM_ADMIN_ROLE);
        t.setCanManageRestrictedResources(canManage);
        t.setCanUseAppHostPath(canManage);
        return t;
    }


    /** 查询当前用户关联的租户。 */
    public List<PlatformTenant> myTenants() {
        TokenUserInfo t = currentOrThrow();
        PlatformUser u = userMapper.selectByUsername(t.getUsername());
        if (u == null) {
            throw new CloudPlatformException(EnumResponseType.USER_UN_LOGIN);
        }
        // 持有平台角色的用户可选择全部启用租户，其余用户按成员关系查询。
        if (!platformRoles.selectRoleCodesByUser(u.getId()).isEmpty()) {
            return tenantMapper.listAll().stream().filter(x -> Byte.valueOf((byte) 1).equals(x.getStatus())).toList();
        }
        return tenantMapper.listTenantsByUser(u.getId());
    }

    private TokenUserInfo currentOrThrow() {
        TokenUserInfo t = auth.current();
        if (t == null) {
            throw new CloudPlatformException(EnumResponseType.USER_UN_LOGIN);
        }
        return t;
    }

    /** token 帽（tenantInfo.tenantId）；平台视图的 base token → null（= 只算平台族） */
    private static String hatTenantId(TokenUserInfo t) {
        return t.getTenantInfo() != null ? t.getTenantInfo().getTenantId() : null;
    }
}
