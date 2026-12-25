package com.coding.auth.internal;

import com.coding.auth.service.ClientAdminService;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.Oauth2JwkMapper;
import org.assertj.core.api.Assertions;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证 Auth 内部管理接口的 JWT 认证与权限校验，包含直连和经网关请求使用的路径。
 */
@SpringJUnitWebConfig(InternalSliceConfig.class)
@TestPropertySource(properties = "platform.internal.jwt.audiences=" + InternalSliceConfig.AUDIENCE)
class InternalChainSecurityTest {

    @Autowired
    WebApplicationContext ctx;

    @Autowired
    ClientAdminService clientAdminService;

    @Autowired
    Oauth2JwkMapper jwkMapper;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        Mockito.reset(clientAdminService, jwkMapper);
        when(clientAdminService.list()).thenReturn(List.of());
        mvc = InternalSliceConfig.mockMvc(ctx);
    }

    @Test
    void noTokenIs401Json() throws Exception {
        mvc.perform(post("/internal/clients/list"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().json("{\"code\":" + EnumResponseType.USER_UN_LOGIN.getCode()
                        + ",\"msg\":\"" + EnumResponseType.USER_UN_LOGIN.getMsg() + "\",\"data\":null}"));
    }

    @Test
    void foreignAudienceIs401() throws Exception {
        mvc.perform(post("/internal/clients/list").header("Authorization", "Bearer " + InternalSliceConfig.token("other")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void platformUserWithViewPermissionPasses() throws Exception {
        mvc.perform(post("/internal/clients/list").header("Authorization", "Bearer " + InternalSliceConfig.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void directAuthUsesCurrentPermissionsEvenWithTheSameJwt() throws Exception {
        JwtPermissionResolver resolver = ctx.getBean(JwtPermissionResolver.class);
        AuthorizationView reader = new AuthorizationView(List.of("reader"), List.of(InternalSliceConfig.VIEW));
        AuthorizationView revoked = new AuthorizationView(List.of("reader"), List.of());
        when(resolver.view("reader", null)).thenReturn(reader);
        String bearer = "Bearer " + InternalSliceConfig.token(InternalSliceConfig.AUDIENCE,
                Map.of("username", "reader", "permissions", List.of(InternalSliceConfig.JWK)));
        mvc.perform(post("/auth/internal/clients/list").contextPath("/auth").header("Authorization", bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
        mvc.perform(post("/auth/internal/clients/delete").contextPath("/auth").header("Authorization", bearer))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        mvc.perform(post("/auth/internal/jwk/generate").contextPath("/auth").header("Authorization", bearer))
                .andExpect(status().isForbidden());
        when(resolver.view("reader", null)).thenReturn(revoked);
        mvc.perform(post("/auth/internal/clients/list").contextPath("/auth").header("Authorization", bearer))
                .andExpect(status().isForbidden());
        verify(clientAdminService).list();
        Mockito.verifyNoMoreInteractions(clientAdminService);
        verify(jwkMapper, never()).insertSelective(any());
    }

    @Test
    void tenantViewAndUnmappedEndpointsAreForbidden() throws Exception {
        String tenant = InternalSliceConfig.token(InternalSliceConfig.AUDIENCE,
                Map.of("username", "alice", "tenantInfo", Map.of("tenantId", "tenant")));
        mvc.perform(post("/internal/clients/list").header("Authorization", "Bearer " + tenant))
                .andExpect(status().isForbidden());
        mvc.perform(post("/internal/clients/scopes").header("Authorization", "Bearer " + InternalSliceConfig.token()))
                .andExpect(status().isForbidden());
        Mockito.verifyNoInteractions(clientAdminService);
    }

    @Test
    void publicAuthenticationRoutesDoNotRunInternalAuthorization() {
        FilterChainProxy proxy = ctx.getBean("springSecurityFilterChain", FilterChainProxy.class);
        for (String path : List.of("/login.html", "/user/login", "/.well-known/openid-configuration",
                "/oauth2/authorize", "/oauth2/token", "/oauth2/jwks")) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/auth" + path);
            request.setContextPath("/auth");
            Assertions.assertThat(proxy.getFilterChains()).noneMatch(chain -> chain.matches(request));
        }
    }

    /** 旧的共享密钥头不再被认：只带它不带 JWT → 401 */
    @Test
    void internalTokenHeaderNoLongerAuthenticates() throws Exception {
        mvc.perform(post("/internal/clients/list").header("X-Platform-Internal-Token", "anything"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void jwkGenerateMovedUnderInternal() throws Exception {
        mvc.perform(post("/internal/jwk/generate").header("Authorization", "Bearer " + InternalSliceConfig.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        verify(jwkMapper).insertSelective(any());
    }

    @Test
    void jwkGenerateRequiresToken() throws Exception {
        mvc.perform(post("/internal/jwk/generate")).andExpect(status().isUnauthorized());
        verify(jwkMapper, never()).insertSelective(any());
    }

    /** 旧路径不再有处理器：不会生成密钥（GlobalExceptionHandler 把「无处理器」包成 HTTP 200 + 非 200 业务码） */
    @Test
    void legacyJwkPathIsGone() throws Exception {
        mvc.perform(post("/jwk/generate").header("Authorization", "Bearer " + InternalSliceConfig.token()))
                .andExpect(jsonPath("$.code").value(Matchers.not(200)));
        verify(jwkMapper, never()).insertSelective(any());
    }
}
