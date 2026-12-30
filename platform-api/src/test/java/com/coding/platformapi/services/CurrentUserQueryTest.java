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
import com.coding.data.models.system.UserTenantInfo;
import com.coding.common.security.AuthContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * /user/me 与 /user/my-tenants 的数据源：token data claim（身份/角色/租户）+ **现算**权限闭包。
 */
class CurrentUserQueryTest {
    AuthContext auth = mock(AuthContext.class);
    PlatformUserMapper userMapper = mock(PlatformUserMapper.class);
    PlatformTenantMapper tenantMapper = mock(PlatformTenantMapper.class);
    JwtPermissionResolver permissionResolver = mock(JwtPermissionResolver.class);
    PlatformUserRoleMapper platformRoles = mock();
    CurrentUserQuery svc = new CurrentUserQuery(auth, userMapper, tenantMapper, permissionResolver, platformRoles);

    /** 权限码自 2026-10-09 起不随 token 下发 → /user/me 必须现算，且租户上下文取自 token 帽。 */
    @Test void me_fills_permissions_from_resolver_using_token_hat() {
        UserTenantInfo hat = new UserTenantInfo();
        hat.setTenantId("t1");
        TokenUserInfo t = TokenUserInfo.builder().username("alice").tenantInfo(hat).build();
        when(auth.current()).thenReturn(t);
        // 当前租户权限只来自解析器，即使缺少用户行也不沿用旧的挂载提示。
        when(permissionResolver.view("alice", "t1"))
                .thenReturn(new AuthorizationView(List.of(), List.of("tenant:workload:list")));

        TokenUserInfo current = svc.me();
        assertThat(current.getPermissions()).containsExactly("tenant:workload:list");
        assertThat(current.getCanManageRestrictedResources()).isFalse();
        assertThat(current.getCanUseAppHostPath()).isFalse();
    }

    /** 仅平台管理员可在租户表单中选择受限配置，其他平台角色只显示切回入口。 */
    @ParameterizedTest
    @CsvSource({"admin, true, true", "operator, true, false", ", false, false"})
    void tenantViewSeparatesRestrictedResourcesFromSwitchingPlatform(String role, boolean canSwitch, boolean canMount) {
        UserTenantInfo tenant = new UserTenantInfo();
        tenant.setTenantId("t1");
        // 切入租户后令牌不携带平台角色，权限码也仅为当前租户的应用写权限。
        TokenUserInfo token = TokenUserInfo.builder().username("alice").tenantInfo(tenant)
                .platformRoles(List.of()).build();
        when(auth.current()).thenReturn(token);
        when(permissionResolver.view("alice", "t1"))
                .thenReturn(new AuthorizationView(List.of(), List.of("tenant:application:write")));
        PlatformUser user = new PlatformUser();
        user.setId("u1");
        user.setStatus((byte) 1);
        // 角色变更后使用数据库的当前结果，不能把平台角色写回租户身份。
        when(userMapper.selectByUsername("alice")).thenReturn(user);
        when(platformRoles.selectRoleCodesByUser("u1")).thenReturn(role == null ? List.of() : List.of(role));

        TokenUserInfo current = svc.me();
        assertThat(current.getCanManageRestrictedResources()).isEqualTo(canMount);
        assertThat(current.getCanUseAppHostPath()).isEqualTo(canMount);
        assertThat(current.getCanSwitchToPlatform()).isEqualTo(canSwitch);
        assertThat(current.getPlatformRoles()).isEmpty();
        assertThat(current.getPermissions()).containsExactly("tenant:application:write");
        verify(platformRoles).selectRoleCodesByUser("u1");
    }

    /** 平台视图以当前授权结果为准，撤回管理员角色后旧令牌不能继续显示应用挂载选项。 */
    @ParameterizedTest
    @CsvSource({"admin, true", "operator, false"})
    void me_passes_null_tenant_for_base_token(String currentRole, boolean canMount) {
        TokenUserInfo token = TokenUserInfo.builder().username("admin").platformRoles(List.of("admin")).build();
        when(auth.current()).thenReturn(token);
        // 解析器收到空租户标识，返回当前平台角色和平台权限。
        when(permissionResolver.view("admin", null))
                .thenReturn(new AuthorizationView(List.of(currentRole), List.of("platform:role:read")));

        TokenUserInfo current = svc.me();
        assertThat(current.getPermissions()).containsExactly("platform:role:read");
        assertThat(current.getCanManageRestrictedResources()).isEqualTo(canMount);
        assertThat(current.getCanUseAppHostPath()).isEqualTo(canMount);
        verifyNoInteractions(userMapper, platformRoles);
    }

    @Test void me_without_claim_is_unlogged_in() {
        when(auth.current()).thenReturn(null);
        assertThatThrownBy(() -> svc.me())
            .isInstanceOf(CloudPlatformException.class)
            .extracting(e -> ((CloudPlatformException) e).getCode())
            .isEqualTo(EnumResponseType.USER_UN_LOGIN.getCode());
    }

    /** my-tenants 不需要权限闭包 → 不该触发解析（省一次缓存查询/查库）。 */
    @Test void my_tenants_does_not_resolve_permissions() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("alice").build());
        PlatformUser u = new PlatformUser();
        u.setId("u1");
        when(userMapper.selectByUsername("alice")).thenReturn(u);
        when(tenantMapper.listTenantsByUser("u1")).thenReturn(List.of());

        svc.myTenants();

        verifyNoInteractions(permissionResolver);
    }

    @Test void my_tenants_resolves_user_id_then_lists() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("alice").build());
        PlatformUser u = new PlatformUser();
        u.setId("u1");
        u.setUsername("alice");
        when(userMapper.selectByUsername("alice")).thenReturn(u);
        PlatformTenant t = new PlatformTenant();
        t.setId("t1");
        when(tenantMapper.listTenantsByUser("u1")).thenReturn(List.of(t));

        assertThat(svc.myTenants()).extracting(PlatformTenant::getId).containsExactly("t1");
    }

    @Test void my_tenants_user_deleted_after_token_is_unlogged_in() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("ghost").build());
        when(userMapper.selectByUsername("ghost")).thenReturn(null);
        assertThatThrownBy(() -> svc.myTenants())
            .isInstanceOf(CloudPlatformException.class)
            .extracting(e -> ((CloudPlatformException) e).getCode())
            .isEqualTo(EnumResponseType.USER_UN_LOGIN.getCode());
    }

    /**
     * 平台侧身份不看成员关系（spec 2026-10-31 §3.2）：全部**启用**租户都进切换器。
     * 这条和 platform-auth 的 {@code TokenExtrasService.resolveTenant} 是同一套判据的两半 ——
     * 只改一半的话，切换器里点得动、切过去 400。
     */
    @Test void a_platform_admin_sees_every_enabled_tenant_without_membership() {
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("admin")
                .platformRoles(List.of("admin")).build());
        PlatformUser u = new PlatformUser();
        u.setId("u1");
        when(userMapper.selectByUsername("admin")).thenReturn(u);

        PlatformTenant enabled = new PlatformTenant();
        enabled.setId("t1");
        enabled.setStatus((byte) 1);
        PlatformTenant disabled = new PlatformTenant();
        disabled.setId("t2");
        disabled.setStatus((byte) 0);
        when(platformRoles.selectRoleCodesByUser(u.getId())).thenReturn(List.of("admin"));
        when(tenantMapper.listAll()).thenReturn(List.of(enabled, disabled));

        assertThat(svc.myTenants()).extracting(PlatformTenant::getId).containsExactly("t1");
        verify(tenantMapper, never()).listTenantsByUser(ArgumentMatchers.anyString());
    }
}
