package com.coding.auth.config;





import com.coding.auth.client.EnabledOnlyRegisteredClientRepository;
import com.coding.auth.grant.SessionRenewalAuthenticationToken;
import com.coding.common.components.jwt.JwtProperties;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.jwt.impl.JweTokenStrategy;
import com.coding.common.components.jwt.impl.JwsTokenStrategy;
import com.coding.auth.grant.SessionRenewalAuthenticationConverter;
import com.coding.auth.grant.SessionRenewalAuthenticationProvider;
import com.coding.auth.service.TokenExtrasService;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.mapper.auth.PlatformUserTenantRoleMapper;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.system.SecurityUser;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.data.models.system.UserTenantInfo;
import com.nimbusds.jose.*;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;

import com.nimbusds.jwt.JWTClaimsSet;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;


import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.jackson.SecurityJacksonModules;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.authentication.ClientSecretAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.JwtEncodingContext;
import org.springframework.security.oauth2.server.authorization.token.JwtGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2RefreshTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenCustomizer;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;
import org.springframework.util.Assert;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;


import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.InvalidKeySpecException;
import java.text.ParseException;
import java.util.*;

import static com.coding.auth.config.CustomClientSetting.*;

/** 配置 OAuth2 授权服务器的过滤链和客户端注册信息存储。 */
@ConditionalOnBean(JwtProperties.class)
@Configuration
public class AuthorizationServerConfig {

    private static final String CUSTOM_CONSENT_PAGE_URI = "/oauth2/consent";


    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private JwsTokenStrategy<SecurityUser> jwsTokenStrategy;

    @Autowired
    private JweTokenStrategy<Object> jweTokenStrategy;


    /** 配置授权服务端点的认证流程和令牌处理组件。 */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityFilterChain authorizationServerSecurityFilterChain(
            HttpSecurity http, SessionRenewalAuthenticationProvider sessionRenewalAuthenticationProvider,
            RegisteredClientRepository registeredClientRepository) {
        OAuth2AuthorizationServerConfigurer configurer = new OAuth2AuthorizationServerConfigurer();
        http
                .securityMatcher(configurer.getEndpointsMatcher())
                .with(configurer, (authorizationServer) ->
                        authorizationServer
                                //授权页面端点
                                .authorizationEndpoint(authorizationEndpoint ->
                                        authorizationEndpoint.consentPage(CUSTOM_CONSENT_PAGE_URI)
                                )
                                //token 端点：追加会话续期 grant（converter + provider），不影响默认 grant。
                                //converter 需自行解析公共客户端 principal（SAS 客户端认证 filter 不覆盖本 grant 形状）
                                .tokenEndpoint(tokenEndpoint -> tokenEndpoint
                                        .accessTokenRequestConverter(new SessionRenewalAuthenticationConverter(registeredClientRepository))
                                        .authenticationProvider(sessionRenewalAuthenticationProvider)
                                )
                                //oidc配置
                                .oidc(Customizer.withDefaults())
                )
                //对请求进行拦截
                .authorizeHttpRequests(authorizeHttpRequests ->
                        authorizeHttpRequests.anyRequest().authenticated())
                //异常处理
                .exceptionHandling(exceptions ->
                        exceptions.defaultAuthenticationEntryPointFor(
                        new LoginUrlAuthenticationEntryPoint("/login.html"),
                                new MediaTypeRequestMatcher(MediaType.TEXT_HTML)
                ))

                //跨域配置
                .cors(Customizer.withDefaults());

        // @formatter:on
        return http.build();
    }

    /** 原始仓库：只给客户端管理用（要能读到已停用的行） */
    @Bean
    public JdbcRegisteredClientRepository jdbcRegisteredClientRepository(JdbcTemplate jdbcTemplate) {
        return new JdbcRegisteredClientRepository(jdbcTemplate);
    }

    /** 授权服务器各端点用的仓库：停用的客户端视为不存在 */
    @Bean
    @Primary
    public RegisteredClientRepository registeredClientRepository(JdbcRegisteredClientRepository jdbcRegisteredClientRepository) {
        return new EnabledOnlyRegisteredClientRepository(jdbcRegisteredClientRepository);
    }


    // 创建一个支持你自定义类的 JsonMapper
    private JsonMapper createCustomJsonMapper() {
        ClassLoader classLoader = getClass().getClassLoader();

        // 创建 validator builder
        BasicPolymorphicTypeValidator.Builder validatorBuilder = BasicPolymorphicTypeValidator.builder()
                .allowIfSubType("com.coding.data.models.system.")
                .allowIfSubType("com.coding.auth.config.CustomClientSetting")
                ;

        // 关键：把 validator 传给 SecurityJacksonModules
        List<JacksonModule> modules = SecurityJacksonModules.getModules(classLoader, validatorBuilder);

        return JsonMapper.builder()
                .addModules(modules)
                .build();
    }

    /**
     * 认证持久化
     */
    @Bean
    public OAuth2AuthorizationService authorizationService(JdbcTemplate jdbcTemplate, RegisteredClientRepository registeredClientRepository ) {
        JdbcOAuth2AuthorizationService oAuth2AuthorizationService = new JdbcOAuth2AuthorizationService(jdbcTemplate, registeredClientRepository);
        oAuth2AuthorizationService.setAuthorizationRowMapper(new JdbcOAuth2AuthorizationService.JsonMapperOAuth2AuthorizationRowMapper(registeredClientRepository, createCustomJsonMapper()));
        oAuth2AuthorizationService.setAuthorizationParametersMapper(new JdbcOAuth2AuthorizationService.JsonMapperOAuth2AuthorizationParametersMapper(createCustomJsonMapper()));

        return oAuth2AuthorizationService;
    }


    /**
     * 会话续期 grant 的认证提供者。
     *
     * <p>仅为本 grant 内联构建等价的 token generator（复用自定义 {@link JwtEncoder} + 现有
     * {@code OAuth2TokenCustomizer<JwtEncodingContext>} bean），不注册为全局 bean ——
     * 因此 authorization_code / refresh_token / token_exchange 等其他 grant 仍使用 SAS 内部默认生成器，行为不变。
     */
    @Bean
    public SessionRenewalAuthenticationProvider sessionRenewalAuthenticationProvider(
            OAuth2AuthorizationService authorizationService,
            JwtEncoder jwtEncoder,
            ObjectProvider<OAuth2TokenCustomizer<JwtEncodingContext>> jwtCustomizers) {
        // 标准 claims（iss/sub/aud/scope/iat/exp/jti）由 JwtGenerator 核心生成；
        // 自定义 claims（data / custom.client.setting）由现有 token customizer bean 补充。
        JwtGenerator jwtGenerator = new JwtGenerator(jwtEncoder);
        List<OAuth2TokenCustomizer<JwtEncodingContext>> customizers = new ArrayList<>();
        jwtCustomizers.orderedStream().forEach(customizers::add);
        if (!customizers.isEmpty()) {
            jwtGenerator.setJwtCustomizer(context -> customizers.forEach(c -> c.customize(context)));
        }
        OAuth2TokenGenerator<? extends OAuth2Token> tokenGenerator = new DelegatingOAuth2TokenGenerator(
                jwtGenerator, new OAuth2AccessTokenGenerator(), new OAuth2RefreshTokenGenerator());
        return new SessionRenewalAuthenticationProvider(authorizationService, tokenGenerator);
    }


    /**
     * 授权持久化
     */
    @Bean
    public OAuth2AuthorizationConsentService authorizationConsentService(JdbcTemplate jdbcTemplate, RegisteredClientRepository registeredClientRepository) {
        return new JdbcOAuth2AuthorizationConsentService(jdbcTemplate, registeredClientRepository);
    }


    /**
     * 为授权服务器的注册客户端、授权记录和授权同意记录提供共用的 JDBC 访问模板。
     *
     * @param dataSource 授权服务器使用的数据源
     * @return 供授权服务器各 JDBC 存储组件使用的模板
     */
    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /**
     * 权限闭包计算（唯一实现，见该类 javadoc）。刻意在此注册而不是在 platform-common 打 {@code @Service}：
     * 三个应用都扫 {@code com.coding.common}，打注解会让 k8s-server 也拿到一个"能查业务权限表"的 bean，
     * 与它零业务逻辑的定位相悖。同样的注册见 platform-api。
     *
     * <p>本应用只在回滚开关打开时用它（默认 token 不带权限闭包）。
     */
    @Bean
    public PermissionClosureService permissionClosureService(PlatformUserMapper userMapper,
                                                             PlatformUserRoleMapper userRoleMapper,
                                                             PlatformUserTenantRoleMapper userTenantRoleMapper,
                                                             PlatformPermissionMapper permissionMapper) {
        return new PermissionClosureService(userMapper, userRoleMapper, userTenantRoleMapper, permissionMapper);
    }

    /**
     1. JwtGenerator 构建初始 claims（issuer, sub, aud, iat, exp...）
     2. jwtCustomizer.customize(jwtEncodingContext)      ← 你改 claims/header
     3. JwsHeader header = jwsHeaderBuilder.build()       ← 固化 header
     4. JwtClaimsSet claims = claimsBuilder.build()        ← 固化 claims（已包含你的自定义内容）
     5. this.jwtEncoder.encode(JwtEncoderParameters.from(header, claims))  ← 签名+编码
     */
    @Bean
    public OAuth2TokenCustomizer<JwtEncodingContext> jwtTokenCustomizer(PlatformUserMapper userMapper, TokenExtrasService extras,
                                                                       PermissionClosureService closureService,
                                                                       @Value("${platform.jwt.permissions-in-token:false}") boolean permissionsInToken) {

        return context -> {
            ClientSettings clientSettings = context.getRegisteredClient().getClientSettings();
            //token 形态（JWS/JWE、对称/非对称）与客户端类别无关，所有 token 都要带上
            setCustomClientSettings(context, clientSettings);

            Object principal = context.getPrincipal().getPrincipal();
            TokenClaimsPolicy.Kind kind = TokenClaimsPolicy.classify(context.getRegisteredClient(), principal);
            if (kind == TokenClaimsPolicy.Kind.NO_USER) {
                return;
            }
            //通过username 查询用户信息
            User securityUser = (User) principal;
            String username = securityUser.getUsername();
            PlatformUser platformUser = userMapper.selectByUsername(username);

            if (platformUser == null || !Byte.valueOf((byte) 1).equals(platformUser.getStatus())) {
                throw new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT,
                        "账号已停用或不存在", null));
            }
            if (kind == TokenClaimsPolicy.Kind.EXTERNAL_USER) {
                //外部客户端只拿显示名，平台角色 / 租户 / 权限一概不给
                context.getClaims().claim("name",
                        TokenClaimsPolicy.externalDisplayName(platformUser.getDisplayName(), username));
                return;
            }

            TokenUserInfo tokenUserInfo = TokenUserInfo.builder()
                    .username(platformUser.getUsername())
                    .email(platformUser.getEmail())
                    .displayName(platformUser.getDisplayName())
                    .status(platformUser.getStatus())
                    .build();

            String tenantId = extractTenantId(context);
            // 即使用户凭平台角色进入租户，租户令牌中的 platformRoles 也置为空列表。
            tokenUserInfo.setPlatformRoles(tenantId == null ? extras.platformRoleCodes(platformUser.getId()) : List.of());
            if (tenantId != null) {
                UserTenantInfo userTenantInfo = extras.resolveTenant(username, tenantId);
                if (userTenantInfo == null) {
                    // 成员查询和平台身份校验均未得到可用租户时，拒绝本次续期。
                    throw new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodes.INVALID_GRANT,
                                    "用户不属于该租户", "https://datatracker.ietf.org/doc/html/rfc6749#section-5.2"));
                }
                tokenUserInfo.setTenantInfo(userTenantInfo);
            }
            //权限闭包：**默认不写进 token**（2026-10-09 起）。它是"无上限的列表装进有硬上限的容器"
            //（WS 握手 query 4KB / HTTP 头 8KB），且带 1 小时保鲜期（规则热加载而主体不热）。
            //改由资源服务器按需解析（PermissionClosureService + platform-api 的 TTL 缓存）。
            //开关只作回滚用：置 true 即恢复旧行为（转换器 claim 优先，会照旧消费它）。
            if (permissionsInToken) {
                tokenUserInfo.setPermissions(closureService.permissions(username, tenantId));
            }

            context.getClaims().claim(jwtProperties.getDataKey(), tokenUserInfo);
        };

    }

    /** 从授权 grant 中提取 session-renewal 携带的 tenant_id；其它 grant（exchange 已退役）恒为 null */
    private static String extractTenantId(JwtEncodingContext context) {
        Object grant = context.getAuthorizationGrant();
        if (grant instanceof SessionRenewalAuthenticationToken t) {
            return t.getTenantId();
        }
        return null;
    }

    /** 设置客户端扩展配置。 */
    public void setCustomClientSettings (JwtEncodingContext context, ClientSettings clientSettings) {

        context.getClaims().claim(CUSTOM_SETTING_KEY, CustomClientSetting.builder()
                        .jwtType(clientSettings.getSetting(CLIENT_SETTING_JWT_TYPE_KEY))
                        .jwsSigAlg(clientSettings.getSetting(CLIENT_SETTING_JWS_SIG_ALG))
                        .jwsSecret(clientSettings.getSetting(CLIENT_SETTING_JWS_SECRET_KEY))
                        .jwsSecretKeyId(clientSettings.getSetting(CLIENT_SETTING_JWS_SECRET_KID_KEY))
                        .jweEncMethod(clientSettings.getSetting(CLIENT_SETTING_JWE_ENC_METHOD_KEY))
                        .jweJwkUrl(context.getRegisteredClient().getClientSettings().getJwkSetUrl())
                        .jweSecret(clientSettings.getSetting(CLIENT_SETTING_JWE_SECRET_KEY))
                        .jweSecretKeyId(clientSettings.getSetting(CLIENT_SETTING_JWE_SECRET_KID_KEY))
                        .jweKeyAlg(clientSettings.getSetting(CLIENT_SETTING_JWE_KEY_ALG_KEY))
                .build());
    }

    /**
     * 按客户端配置签名，签名载荷中排除内部客户端设置。令牌类型为 {@code JWE} 时再加密签名结果。
     *
     * @param jwkSource 未使用客户端 HMAC 密钥时，按签名算法和用途选择服务端密钥
     * @param jweEncoder 按客户端设置加密已签名令牌的编码器
     * @return 生成签名令牌或加密令牌的 JWT 编码器
     */
    @Bean
    public JwtEncoder jwtEncoder(JWKSource<SecurityContext> jwkSource, CustomJweEncoder jweEncoder) {
        return parameters -> {

            Assert.notNull(parameters, "parameters cannot be null");

            if (parameters.getJwsHeader() == null) {
                throw new JwtEncodingException("jws header 不能为空");
            }

            JwtClaimsSet claims = parameters.getClaims();
            CustomClientSetting customClientSetting = claims.getClaim(CUSTOM_SETTING_KEY);

            //构建新的 jwt 补充自定义数据
            JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder();
            for (Map.Entry<String, Object> e : claims.getClaims().entrySet()) {
                //不对透传customSetting 放入claim
                if (!CUSTOM_SETTING_KEY.equals(e.getKey())) {
                    builder.claim(e.getKey(), e.getValue());
                }
            }
            builder.issueTime(Date.from(claims.getIssuedAt()));
            builder.notBeforeTime(Date.from(claims.getIssuedAt()));
            builder.expirationTime(Date.from(claims.getExpiresAt()));

            JWTClaimsSet jwtClaimsSet = builder.build();

            //先进行jws签名
            try {
                String finalToken;
                JWK jwk;
                //对称算法签名
                if (JWSAlgorithm.Family.HMAC_SHA.contains(JWSAlgorithm.parse(customClientSetting.getJwsSigAlg())) &&
                        StringUtils.hasText(customClientSetting.getJwsSecret())) {
                    //对称算法的密钥（对称密钥是使用非对称加密的方式存储在数据库的，所以下面需要解密）
                    String jwsSecret = customClientSetting.getJwsSecret();

                    //明文密钥
                    String realSecret =  jweTokenStrategy.getData(jwsSecret);

                    //对称密钥jwk
                    jwk = new OctetSequenceKey.Builder(realSecret.getBytes(StandardCharsets.UTF_8))
                            .algorithm(JWSAlgorithm.parse(customClientSetting.getJwsSigAlg()))
                            .keyUse(KeyUse.SIGNATURE)
                            .build();
                } else {
                    //非对称签名算法 匹配只用来签名的
                    JWKMatcher jwkMatcher = new JWKMatcher.Builder()
                            .algorithm(JWSAlgorithm.parse(customClientSetting.getJwsSigAlg()))
                            .keyUse(KeyUse.SIGNATURE)
                            .build();
                    //获取 server 配置的 JWK
                    List<JWK> jwkList = jwkSource.get(new JWKSelector(jwkMatcher), null);
                    if (CollectionUtils.isEmpty(jwkList)) {
                        throw new JwtEncodingException("未找到匹配的JWK");
                    }
                    //非对称密钥jwk
                    jwk = jwkList.getFirst();
                }
                //签名
                finalToken = jwsTokenStrategy.sign(jwtClaimsSet, jwk);

                String jwtType = customClientSetting.getJwtType();

                Map<String, Object> headers;
                //如果客户端需要JWE方式进行加密
                if (StringUtils.hasText(jwtType) && jwtType.equals("JWE")) {
                    CustomJweEncoder.JWEData jweData = jweEncoder.encode(finalToken, customClientSetting);
                    finalToken = jweData.data();
                    headers = jweData.jweHeader().toJSONObject();
                } else {
                    //构建新的header, 不进行jwe加密，keyID就是自己库内的keyID
                    headers = new JWSHeader.Builder(JWSAlgorithm.parse(jwk.getAlgorithm().getName()))
                            .keyID(jwk.getKeyID())
                            .type(JOSEObjectType.JWT)
                            .build()
                            .toJSONObject();
                }

                return new Jwt(finalToken, claims.getIssuedAt(), claims.getExpiresAt(),
                        headers, claims.getClaims());

            } catch (NoSuchAlgorithmException | InvalidKeySpecException | JOSEException e) {
                throw new JwtEncodingException("jwt 签名失败");
            } catch (ParseException e) {
                throw new RuntimeException(e);
            }
        };
    }




    /** 构建使用客户端密钥进行身份验证的提供器。 */
    @Bean
    public ClientSecretAuthenticationProvider clientSecretAuthenticationProvider(RegisteredClientRepository registeredClientRepository ,
                                                                                 OAuth2AuthorizationService authorizationService ,
                                                                                 PasswordEncoder passwordEncoder) {
        ClientSecretAuthenticationProvider clientSecretAuthenticationProvider =
                new ClientSecretAuthenticationProvider(registeredClientRepository, authorizationService);

        clientSecretAuthenticationProvider.setPasswordEncoder(passwordEncoder);
        return clientSecretAuthenticationProvider;
    }

    /** 定义授权服务器的端点配置。 */
    @Bean
    public AuthorizationServerSettings authorizationServerSettings() {
        return AuthorizationServerSettings.builder().build();
    }

    /** 提供口令编码与匹配所用的编码器。 */
    @Bean
    public PasswordEncoder passwordEncoder () {
        return new BCryptPasswordEncoder();
    }


}
