package com.coding.common.components.jwt;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * claim → authority 映射。权限码自 2026-10-09 起不再随 token 下发，故本测试同时钉住两条来源：
 * claim 有就用 claim（回滚期），没有就按需解析（常态），解析失败 fail-closed 且不掀翻认证链。
 */
class PlatformJwtAuthenticationConverterTest {

    /** 常态：token 不带 permissions，权限码由解析器给。 */
    private static final JwtPermissionResolver NO_RESOLVE = JwtPermissionResolver.noop();

    private Jwt jwt(Map<String, Object> data) {
        return jwt(data, null);
    }

    private Jwt jwt(Map<String, Object> data, String subject) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("data", data);
        if (subject != null) {
            claims.put("sub", subject);
        }
        return new Jwt("raw", Instant.now(), Instant.now().plusSeconds(60), Map.of("alg", "none"), claims);
    }

    private PlatformJwtAuthenticationConverter converter(String dataKey) {
        return new PlatformJwtAuthenticationConverter(dataKey, NO_RESOLVE);
    }

    @Test
    void effectiveRolesComeOnlyFromCurrentView() {
        JwtPermissionResolver resolver = Mockito.mock(JwtPermissionResolver.class);
        Mockito.when(resolver.view("alice", null)).thenReturn(
                new AuthorizationView(List.of("auditor"), List.of("platform:tenant:read")),
                new AuthorizationView(List.of(), List.of()));
        PlatformJwtAuthenticationConverter convert = new PlatformJwtAuthenticationConverter("data", resolver);
        Jwt old =
                jwt(Map.of("username","alice","platformRoles",List.of("admin"),"permissions",List.of("platform:write")));
        assertThat(authorities((JwtAuthenticationToken) convert.convert(old)))
                .containsExactlyInAnyOrder("PLATFORM:auditor", "PLATFORM_SCOPE", "PERM:platform:tenant:read");
        assertThat(authorities((JwtAuthenticationToken) convert.convert(old))).isEmpty();
    }

    @Test
    void resolves_permissions_when_claim_absent() {
        ArrayList<String> asked = new ArrayList<String>();
        JwtPermissionResolver resolver = (JwtPermissionResolver) (username, tenantId) -> {
            asked.add(username + "|" + tenantId);
            return List.of("tenant:workload:list");
        };
        LinkedHashMap<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("username", "alice");
        data.put("platformRoles", List.of("audit-reader"));
        data.put("tenantInfo", Map.of("tenantId", "t1"));

        JwtAuthenticationToken tok = (JwtAuthenticationToken)
                new PlatformJwtAuthenticationConverter("data", resolver).convert(jwt(data));

        assertThat(asked).containsExactly("alice|t1");
        assertThat(authorities(tok)).contains("PERM:tenant:workload:list");
    }

    /** 平台视图（base token，无 tenantInfo）→ tenantId 传 null，实现方只算平台族。 */
    @Test
    void resolves_with_null_tenant_for_base_token() {
        ArrayList<String> asked = new ArrayList<String>();
        JwtPermissionResolver resolver = (JwtPermissionResolver) (username, tenantId) -> {
            asked.add(String.valueOf(tenantId));
            return List.of();
        };
        LinkedHashMap<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("username", "admin");

        new PlatformJwtAuthenticationConverter("data", resolver).convert(jwt(data));

        assertThat(asked).containsExactly("null");
    }

    /** claim 存在时**不得**再解析（回滚开关打开期间行为必须与改动前逐字一致）。 */
    @Test
    void lookupFailureOrInvalidMembershipRejectsOldJwt() {
        JwtPermissionResolver resolver = Mockito.mock(JwtPermissionResolver.class);
        Mockito.when(resolver.view("alice","t1")).thenReturn(null).thenThrow(new IllegalStateException());
        PlatformJwtAuthenticationConverter converter = new PlatformJwtAuthenticationConverter("data", resolver);
        Jwt old = jwt(Map.of("username","alice","tenantInfo",Map.of("tenantId","t1"),"platformRoles",List.of("admin")));
        for (int i=0; i<2; i++) {
            Assertions.assertThatThrownBy(() -> converter.convert(old))
                    .isInstanceOf(InvalidBearerTokenException.class);
        }
        Assertions.assertThatThrownBy(() -> converter.convert(jwt(Map.of("tenantInfo", Map.of()))))
                .isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test
    void resolver_falls_back_to_subject_when_username_missing() {
        ArrayList<String> asked = new ArrayList<String>();
        JwtPermissionResolver resolver = (JwtPermissionResolver) (username, tenantId) -> {
            asked.add(username);
            return List.of();
        };

        new PlatformJwtAuthenticationConverter("data", resolver).convert(jwt(new LinkedHashMap<>(), "bob"));

        assertThat(asked).containsExactly("bob");
    }

    /** 空白权限码不生成 authority（claim 路径的既有行为，别被重构改掉）。 */
    @Test
    void ignoresEmbeddedGrantsEvenWhenNoResolverGrantsExist() {
        Jwt old = jwt(Map.of("permissions",List.of("tenant:write"),"platformRoles",List.of("admin")));
        assertThat(authorities((JwtAuthenticationToken) converter("data").convert(old))).isEmpty();
    }

    @Test
    void tenant_member_has_no_platform_side_mark() {
        LinkedHashMap<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("platformRoles", List.of());
        data.put("permissions", List.of("tenant:workload:list"));
        data.put("tenantInfo", Map.of("tenantId", "t1"));

        JwtAuthenticationToken tok = (JwtAuthenticationToken) converter("data").convert(jwt(data));

        assertThat(authorities(tok)).doesNotContain(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY);
    }

    /** claim 缺失（老 token / 非本平台 token）同样不得凭空获得平台侧身份。 */
    @Test
    void missing_platform_roles_claim_has_no_platform_side_mark() {
        LinkedHashMap<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("permissions", List.of("tenant:workload:list"));

        JwtAuthenticationToken tok = (JwtAuthenticationToken) converter("data").convert(jwt(data));

        assertThat(authorities(tok)).doesNotContain(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY);
    }

    /** 空白角色码不算数（与 PLATFORM:<code> 展开同一判据）。 */
    @Test
    void blank_role_code_does_not_grant_platform_side() {
        LinkedHashMap<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("platformRoles", List.of("  ", ""));

        JwtAuthenticationToken tok = (JwtAuthenticationToken) converter("data").convert(jwt(data));

        assertThat(authorities(tok)).doesNotContain(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY);
    }

    private Set<String> authorities(JwtAuthenticationToken tok) {
        return tok.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }
}
