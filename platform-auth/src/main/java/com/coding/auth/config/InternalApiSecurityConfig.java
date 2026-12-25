package com.coding.auth.config;

import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.components.jwt.PlatformJwtValidators;
import com.coding.common.components.permission.PermissionDecider;
import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * 内部接口链（{@code /internal/**}：客户端管理、JWK 生成），挂在平台网关后面（网关 spec §7）。
 *
 * <ul>
 *   <li><b>认证</b>：网关透传的用户 JWT，用 auth 自己的 {@link JWKSource} 验签（签发方就是自己，不走 jwks 网络往返），
 *       aud 白名单与 platform-api 同一份值。原先的共享密钥头（{@code X-Platform-Internal-Token}）已删。</li>
 *   <li>授权使用与网关相同的接口规则，直连 Auth 也必须具备当前平台视图下的对应权限。</li>
 *   <li>无会话、不走表单登录（未带凭据不会被 302 到 login.html）。排在默认链之前、授权服务器链之后。</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class InternalApiSecurityConfig {

    /** 为内部接口配置令牌校验和端点授权规则。 */
    @Bean
    @Order(1)
    public SecurityFilterChain internalSecurityFilterChain(HttpSecurity http,
                                                           JWKSource<SecurityContext> jwkSource, JwtPermissionResolver permissions,
                                                           PlatformPermissionMapper rules,
                                                           @Value("${platform.internal.jwt.audiences:}") String audiences,
                                                           @Value("${jwt.data-key:data}") String dataKey) throws Exception {
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(processor(jwkSource));
        // 为空拒启（withAudiences 内部判），不静默退化成「任何客户端签的 token 都收」
        decoder.setJwtValidator(PlatformJwtValidators.withAudiences(
                Arrays.stream(audiences.split(",")).filter(StringUtils::hasText).map(String::trim).toList()));

        http.securityMatcher("/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(a -> a.anyRequest().access((auth, context) ->
                        authorize(auth.get(), context.getRequest(), rules)))
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) -> unauthorized(response))
                        .accessDeniedHandler((request, response, ex) -> error(response,
                                HttpServletResponse.SC_FORBIDDEN, EnumResponseType.NON_AUTH_ENTRY_POINT)))
                .oauth2ResourceServer(o -> o
                        .authenticationEntryPoint((request, response, ex) -> unauthorized(response))
                        .jwt(j -> j.decoder(decoder).jwtAuthenticationConverter(
                                new PlatformJwtAuthenticationConverter(dataKey, permissions))));
        return http.build();
    }

    private static AuthorizationDecision authorize(Authentication auth, HttpServletRequest request,
                                                   PlatformPermissionMapper rules) {
        if (!(auth instanceof JwtAuthenticationToken) || !auth.isAuthenticated()) {
            return new AuthorizationDecision(false);
        }
        List<String> authorities = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
        if (!authorities.contains(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY)) {
            return new AuthorizationDecision(false);
        }
        // 仅内部管理请求读取本服务的规则，权限变更提交后立即生效。登录和授权协议走独立的链。
        PermissionRegistry registry = new PermissionRegistry(rules.selectActiveApiByService(PlatformServices.AUTH)
                .stream().map(PermissionRegistry.Rule::from).toList());
        // 权限表按服务内路径匹配。去掉 /auth 上下文后保留 /internal 前缀。
        String path = request.getRequestURI().substring(request.getContextPath().length());
        PermissionDecider.Decision decision = new PermissionDecider(registry).decide(
                PlatformServices.AUTH, request.getMethod(), path, authorities, false);
        return new AuthorizationDecision(decision instanceof PermissionDecider.Allow);
    }

    /** 与授权服务器自己的解码器同一套算法族（RS/ES/PS），密钥取自 auth 的 JWKSource */
    private static DefaultJWTProcessor<SecurityContext> processor(JWKSource<SecurityContext> jwkSource) {
        Set<JWSAlgorithm> algs = Set.of(JWSAlgorithm.RS256, JWSAlgorithm.RS384, JWSAlgorithm.RS512,
                JWSAlgorithm.ES256, JWSAlgorithm.ES384, JWSAlgorithm.ES512,
                JWSAlgorithm.PS256, JWSAlgorithm.PS384, JWSAlgorithm.PS512);
        DefaultJWTProcessor<SecurityContext> p = new DefaultJWTProcessor<>();
        p.setJWSKeySelector(new JWSVerificationKeySelector<>(algs, jwkSource));
        // exp/nbf/aud 由 Spring 的 validator 统一判，这里不重复
        p.setJWTClaimsSetVerifier((claims, context) -> {
        });
        return p;
    }

    private static void unauthorized(HttpServletResponse response) throws IOException {
        error(response, HttpServletResponse.SC_UNAUTHORIZED, EnumResponseType.USER_UN_LOGIN);
    }

    private static void error(HttpServletResponse response, int status, EnumResponseType type) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":" + type.getCode() + ",\"msg\":\"" + type.getMsg() + "\",\"data\":null}");
    }
}
