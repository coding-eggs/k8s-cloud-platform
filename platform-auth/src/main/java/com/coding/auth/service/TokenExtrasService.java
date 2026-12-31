package com.coding.auth.service;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.system.UserTenantInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/** Users with platform roles can enter enabled tenants. Grants are resolved at request time. */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenExtrasService {
    private final PlatformUserRoleMapper userRoleMapper;
    private final PlatformTenantMapper tenantMapper;
    private final PlatformUserMapper userMapper;

    /**
     * 读取用户的平台角色编码。
     *
     * @param userId 用户标识
     */
    public List<String> platformRoleCodes(String userId) {
        return userRoleMapper.selectRoleCodesByUser(userId);
    }

    /**
     * 解析令牌中使用的租户信息。
     *
     * @param username 用于查询租户成员关系及平台角色的登录名
     * @param tenantId 请求切换到的租户标识，缺失或为空白时不解析租户
     * @return 优先返回成员身份，其次核对平台角色和租户状态，无法进入目标租户时返回 {@code null}
     */
    @Nullable
    public UserTenantInfo resolveTenant(String username, String tenantId) {
        if (!StringUtils.hasText(tenantId)) {
            return null;
        }

        // 成员优先：绝大多数调用是普通租户用户，走原来那条（一次 join 查询）
        UserTenantInfo byMembership = tenantMapper.selectTenantByUser(username, tenantId);
        if (byMembership != null) {
            return byMembership;
        }

        // 平台侧身份兜底：角色非空 + 租户存在且启用
        PlatformUser user = userMapper.selectByUsername(username);
        if (user == null || !Byte.valueOf((byte) 1).equals(user.getStatus())) {
            log.warn("平台身份切换租户被拒：用户不存在 username={}", username);
            return null;
        }
        List<String> roles = platformRoleCodes(user.getId());
        if (roles == null || roles.isEmpty()) {
            return null;   // 普通租户用户：不是成员就是不能进，不刷日志（误切很常见）
        }

        PlatformTenant tenant = tenantMapper.selectByPrimaryKey(tenantId);
        if (tenant == null || tenant.getDeletedAt() != null) {
            log.warn("平台身份切换租户被拒：租户不存在或已删除 tenantId={} user={}", tenantId, username);
            return null;
        }
        if (tenant.getStatus() == null || tenant.getStatus() != 1) {
            log.warn("平台身份切换租户被拒：租户未启用 tenantId={} status={} user={}",
                    tenantId, tenant.getStatus(), username);
            return null;
        }

        // 平台角色校验通过后只为本次签发构造租户上下文，不写入租户成员关系。
        UserTenantInfo info = new UserTenantInfo();
        info.setUserId(user.getId());
        info.setTenantId(tenant.getId());
        info.setTenantName(tenant.getName());
        info.setServiceAccount(tenant.getServiceAccount());
        return info;
    }
}
