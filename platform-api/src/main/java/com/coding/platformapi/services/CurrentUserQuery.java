package com.coding.platformapi.services;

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

    private final AuthContext auth;
    private final PlatformUserMapper userMapper;
    private final PlatformTenantMapper tenantMapper;
    private final JwtPermissionResolver permissionResolver;

    private final PlatformUserRoleMapper platformRoles;

    /** 读取当前登录用户的信息。 */
    public TokenUserInfo me() {
        TokenUserInfo t = currentOrThrow();
        // 用当前用户名和令牌中的租户范围重新解析权限，平台视图不传租户标识。
        t.setPermissions(permissionResolver.resolve(t.getUsername(), hatTenantId(t)));
        // 切回平台的资格单独按平台角色查询，当前权限列表仍按令牌中的租户上下文解析。
        if (t.getTenantInfo() != null) {
            PlatformUser user = userMapper.selectByUsername(t.getUsername());
            t.setCanSwitchToPlatform(user != null && !platformRoles.selectRoleCodesByUser(user.getId()).isEmpty());
        }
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
