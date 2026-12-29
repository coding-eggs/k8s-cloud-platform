package com.coding.auth.service;

import com.coding.auth.client.ClientAdminRequest;
import com.coding.auth.client.ClientSecrets;
import com.coding.auth.client.ClientType;
import com.coding.auth.client.PlatformClientSettings;
import com.coding.auth.client.PlatformScopes;
import com.coding.auth.grant.SessionRenewalGrantType;
import com.coding.common.exception.CloudPlatformException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.ConfigurationSettingNames;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.util.StringUtils;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWE_ENC_METHOD_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWE_KEY_ALG_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWE_SECRET_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWE_SECRET_KID_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWS_SECRET_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWS_SECRET_KID_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWS_SIG_ALG;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWT_TYPE_KEY;
import static com.coding.auth.service.ClientTokenForms.invalid;

/**
 * 创建与更新外部 OAuth 客户端。更新时未提交的字段沿用原记录中的配置。
 * 历史授权项、认证方式和范围可在原记录中保留，新增值必须通过当前可选项校验。
 * 新密钥由服务端生成并仅在本次响应中返回，旧客户端密钥的过期时间随摘要一起保留。
 */
final class ExternalClientAssembler {

    static final String AUTH_CODE = AuthorizationGrantType.AUTHORIZATION_CODE.getValue();
    static final String REFRESH = AuthorizationGrantType.REFRESH_TOKEN.getValue();
    static final String CLIENT_CREDENTIALS = AuthorizationGrantType.CLIENT_CREDENTIALS.getValue();
    static final String DEVICE_CODE = AuthorizationGrantType.DEVICE_CODE.getValue();
    static final String SESSION_RENEWAL = SessionRenewalGrantType.VALUE;

    static final String BASIC = ClientAuthenticationMethod.CLIENT_SECRET_BASIC.getValue();
    static final String POST = ClientAuthenticationMethod.CLIENT_SECRET_POST.getValue();
    static final String PRIVATE_KEY_JWT = ClientAuthenticationMethod.PRIVATE_KEY_JWT.getValue();
    static final String NONE = ClientAuthenticationMethod.NONE.getValue();

    /** 切换算法时只带回仍适用的密钥和版本，未列入此处的扩展设置保留原值。 */
    private static final Set<String> TOKEN_FORM_SETTINGS = Set.of(
            CLIENT_SETTING_JWS_SIG_ALG, CLIENT_SETTING_JWS_SECRET_KEY, CLIENT_SETTING_JWS_SECRET_KID_KEY,
            CLIENT_SETTING_JWE_KEY_ALG_KEY, CLIENT_SETTING_JWE_ENC_METHOD_KEY,
            CLIENT_SETTING_JWE_SECRET_KEY, CLIENT_SETTING_JWE_SECRET_KID_KEY);

    private final ClientSecretSealer sealer;
    private final PasswordEncoder passwordEncoder;

    ExternalClientAssembler(ClientSecretSealer sealer, PasswordEncoder passwordEncoder) {
        this.sealer = sealer;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * SAS 只对「PKCE 换 token」请求做公共客户端认证，所以设备码 / 客户端凭据都要求客户端能认证自己（机密）；
     * SAS 也不给公共客户端发 refresh_token。会话续期按 client_id 认客户端，两类都行。
     */
    static Set<String> allowedGrants(ClientType type) {
        return type == ClientType.PUBLIC ? Set.of(AUTH_CODE, SESSION_RENEWAL)
                : Set.of(AUTH_CODE, REFRESH, CLIENT_CREDENTIALS, DEVICE_CODE, SESSION_RENEWAL);
    }

    static Set<String> allowedAuthMethods(ClientType type) {
        return type == ClientType.PUBLIC ? Set.of(NONE) : Set.of(BASIC, POST, PRIVATE_KEY_JWT, NONE);
    }

    static boolean needsSecret(Collection<String> methods) {
        return methods.contains(BASIC) || methods.contains(POST);
    }

    /**
     * 创建和编辑外部客户端共用的组装入口。校验完成后由管理服务保存注册记录。
     *
     * @param id 注册记录主键
     * @param clientId 创建时确定的客户端标识，编辑时使用原标识
     * @param type 创建时选定或由原有认证方式确定的客户端类型
     * @param existing 已登记的客户端，创建时为空
     * @param req 本次提交的配置
     * @param out 仅收集本次生成、需要向调用方展示一次的密钥
     * @return 待保存的注册客户端
     * @throws CloudPlatformException 授权、认证、令牌或密钥配置不符合客户端类型的要求
     */
    RegisteredClient assemble(String id, String clientId, ClientType type, RegisteredClient existing,
                              ClientAdminRequest req, ClientSecrets out) {
        // 授权方式决定是否要求登录回调，以及后续 PKCE 配置的适用范围。
        Set<String> grants = resolveGrantTypes(type, existing, req);
        // 合并认证方式，后续据此校验公钥地址并决定是否配置客户端密钥。
        Set<String> methods = resolveAuthenticationMethods(type, existing, req);
        boolean authCode = grants.contains(AUTH_CODE);

        // 允许保留当前记录的历史范围，新增范围必须来自平台目录。
        Set<String> scopeChoices = new LinkedHashSet<>();
        PlatformScopes.CATALOG.forEach(scope -> scopeChoices.add(scope.getName()));
        Set<String> scopes = choose(req.getScopes(), existing == null ? null : existing.getScopes(), scopeChoices,
                "不支持的 scope，可选 ");

        // 登录回调未提交时沿用旧值，授权码模式至少保留一个回调地址。
        Set<String> redirects = pick(req.getRedirectUris(), existing == null ? null : existing.getRedirectUris());
        if (authCode && redirects.isEmpty()) {
            throw invalid("授权码模式至少需要一个回调地址");
        }
        // 登出回调独立合并，未提交时沿用旧值，允许显式清空。
        Set<String> postLogout = pick(req.getPostLogoutRedirectUris(),
                existing == null ? null : existing.getPostLogoutRedirectUris());

        // 合并访问令牌和刷新令牌的有效期。
        TokenSettings tokens = resolveTokenSettings(existing, req);
        // 合并授权确认选项，结合授权和认证方式校验 PKCE 与公钥地址。
        ClientSettings base = resolveClientSettings(type, existing, req, authCode, methods);

        // 只重建本次管理的签名和加密配置。原设置用于核对旧密钥是否仍可复用。
        Map<String, Object> settings = new LinkedHashMap<>(base.getSettings());
        settings.keySet().removeAll(TOKEN_FORM_SETTINGS);
        // 先确定签名算法及密钥，即使最终输出加密令牌也需要签名。
        applyJws(type, base, req, settings, out);
        if (ClientTokenForms.JWE.equals(base.getSetting(CLIENT_SETTING_JWT_TYPE_KEY))) {
            // 加密令牌仍要先签名，切回 JWS 时不再写入 JWE 算法、密钥和版本标识。
            applyJwe(type, base, req, settings, out);
        }

        // 更新沿用标识和签发时间，明文密钥不写入注册记录。
        String name = firstText(req.getClientName(), existing == null ? null : existing.getClientName(), clientId);
        RegisteredClient.Builder client = RegisteredClient.withId(id)
                .clientId(clientId)
                .clientName(name)
                .clientIdIssuedAt(existing == null ? Instant.now() : existing.getClientIdIssuedAt())
                .clientSettings(ClientSettings.withSettings(settings).build())
                .tokenSettings(tokens);
        if (needsSecret(methods)) {
            // 只有 Basic 和 Post 使用客户端密钥，移除两种认证方式后不再保留旧摘要和期限。
            applyClientSecret(client, existing, out);
        }
        methods.forEach(method -> client.clientAuthenticationMethod(new ClientAuthenticationMethod(method)));
        grants.forEach(grant -> client.authorizationGrantType(new AuthorizationGrantType(grant)));
        scopes.forEach(client::scope);
        redirects.forEach(client::redirectUri);
        postLogout.forEach(client::postLogoutRedirectUri);
        return client.build();
    }

    /** 刷新令牌必须随授权码或设备码使用。历史授权项只允许在原记录中保留。 */
    private static Set<String> resolveGrantTypes(ClientType type, RegisteredClient existing, ClientAdminRequest req) {
        Collection<String> saved = existing == null ? null : existing.getAuthorizationGrantTypes().stream()
                .map(AuthorizationGrantType::getValue).toList();
        // 在当前类型允许的授权方式之外，只放行原记录已有的选项。
        Set<String> grants = choose(req.getGrantTypes(), saved, allowedGrants(type), type + " 客户端的授权方式只能是 ");
        if (grants.isEmpty()) {
            throw invalid("至少选择一种授权方式");
        }
        if (grants.contains(REFRESH) && !grants.contains(AUTH_CODE) && !grants.contains(DEVICE_CODE)) {
            throw invalid("refresh_token 必须与授权码或设备码一起使用");
        }
        return grants;
    }

    /** 仅创建时未指定认证方式才采用默认值，不能把主动清空机密认证方式解释为启用 Basic。 */
    private static Set<String> resolveAuthenticationMethods(ClientType type, RegisteredClient existing,
                                                            ClientAdminRequest req) {
        if (existing == null && req.getClientAuthenticationMethods() == null) {
            return Set.of(type == ClientType.PUBLIC ? NONE : BASIC);
        }
        Collection<String> saved = existing == null ? null : existing.getClientAuthenticationMethods().stream()
                .map(ClientAuthenticationMethod::getValue).toList();
        // 校验新增认证方式是否适用于该类型，未提交时沿用已登记的集合。
        Set<String> methods = choose(req.getClientAuthenticationMethods(), saved, allowedAuthMethods(type),
                type + " 客户端的认证方式只能是 ");
        // 公共客户端固定使用 none。机密客户端可以同时登记 none，但不能缺少其他认证方式。
        if (type == ClientType.PUBLIC && methods.isEmpty()) {
            return Set.of(NONE);
        }
        if (type == ClientType.CONFIDENTIAL && (methods.isEmpty() || methods.stream().allMatch(NONE::equals))) {
            throw invalid("机密客户端至少需要一种能认证自己的方式（client_secret_basic / client_secret_post / private_key_jwt）");
        }
        return methods;
    }

    /** 新建时使用平台默认令牌配置，更新时保留未在管理表单中开放的授权码和设备码时长等设置。 */
    private static TokenSettings resolveTokenSettings(RegisteredClient existing, ClientAdminRequest req) {
        TokenSettings old = existing == null ? null : existing.getTokenSettings();
        Duration accessTtl = ttl(req.getAccessTokenTimeToLive(),
                old == null ? null : old.getAccessTokenTimeToLive(), 3600);
        Duration refreshTtl = ttl(req.getRefreshTokenTimeToLive(),
                old == null ? null : old.getRefreshTokenTimeToLive(), 604800);
        // 仅按秒校验范围，未提交的时长保留库中原有精度。
        if (accessTtl.toSeconds() < 60 || accessTtl.toSeconds() > 86400) {
            throw invalid("Access Token 有效期需在 60~86400 秒之间");
        }
        if (refreshTtl.toSeconds() < 300) {
            throw invalid("Refresh Token 有效期不能小于 300 秒");
        }
        // 新建仍使用自包含令牌且不复用刷新令牌。普通编辑沿用原记录，仅修改两项有效期。
        TokenSettings.Builder tokens = old == null
                ? TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.SELF_CONTAINED).reuseRefreshTokens(false)
                : TokenSettings.withSettings(old.getSettings());
        return tokens.accessTokenTimeToLive(accessTtl).refreshTokenTimeToLive(refreshTtl).build();
    }

    /** 合并基础配置。保留已有启停状态和扩展字段，签名及加密密钥交由各自的算法规则决定。 */
    private static ClientSettings resolveClientSettings(ClientType type, RegisteredClient existing,
                                                        ClientAdminRequest req, boolean authCode, Set<String> methods) {
        ClientSettings old = existing == null ? null : existing.getClientSettings();
        boolean consent = req.getRequireAuthorizationConsent() != null ? req.getRequireAuthorizationConsent()
                : old == null || old.isRequireAuthorizationConsent();

        // 只启用会话续期时存储的 false 不适用于新增的授权码。公共客户端不能主动关闭 PKCE。
        boolean pkce = false;
        if (authCode) {
            pkce = req.getRequireProofKey() != null ? req.getRequireProofKey()
                    : type == ClientType.PUBLIC || old == null || old.isRequireProofKey();
            if (!pkce && type == ClientType.PUBLIC) {
                throw invalid("公共客户端没有密钥，授权码必须用 PKCE");
            }
        }

        // 未传地址沿用原值，显式空白表示清除。私钥认证和非对称 JWE 均校验这次合并后的地址。
        String jwkUrl = req.getJweJwkUrl();
        if (jwkUrl == null && old != null) {
            jwkUrl = old.getJwkSetUrl();
        }
        if (methods.contains(PRIVATE_KEY_JWT) && !StringUtils.hasText(jwkUrl)) {
            throw invalid("private_key_jwt 认证必须填写对方的公钥地址（JWK Set URL）");
        }
        // 令牌类型按请求、原设置、JWS 的顺序取首个非空值。
        String jwtType = firstText(req.getJwtType(), str(old, CLIENT_SETTING_JWT_TYPE_KEY), ClientTokenForms.JWS);
        if (!ClientTokenForms.JWS.equals(jwtType) && !ClientTokenForms.JWE.equals(jwtType)) {
            throw invalid("token 类型只能是 JWS 或 JWE");
        }

        ClientSettings.Builder settings = old == null ? ClientSettings.builder()
                : ClientSettings.withSettings(old.getSettings());
        if (StringUtils.hasText(jwkUrl)) {
            settings.jwkSetUrl(jwkUrl);
        } else {
            settings.settings(values -> values.remove(ConfigurationSettingNames.Client.JWK_SET_URL));
        }
        // 普通编辑不改变停用标记，启停仍由独立接口负责。
        boolean enabled = existing == null || PlatformClientSettings.isEnabled(existing);
        return settings.requireProofKey(pkce)
                .requireAuthorizationConsent(consent)
                .setting(PlatformClientSettings.ENABLED_KEY, enabled)
                .setting(CLIENT_SETTING_JWT_TYPE_KEY, jwtType)
                .build();
    }

    /** 更换 HMAC 算法或尚无密钥时才生成新密钥。同一算法复用原密文和版本标识。 */
    private void applyJws(ClientType type, ClientSettings base, ClientAdminRequest req, Map<String, Object> settings,
                          ClientSecrets out) {
        // 保留原签名算法，后续据此判断能否复用已封装的密钥。
        String oldAlg = str(base, CLIENT_SETTING_JWS_SIG_ALG);
        // 本次未指定签名算法时先保留原值，原值也为空才用默认算法。
        String algorithm = firstText(req.getJwsSigAlg(), oldAlg, ClientTokenForms.DEFAULT_JWS_ALG);
        // 写入配置前校验合并后的算法，沿用旧值也要通过校验。
        ClientTokenForms.checkJwsAlg(algorithm);
        settings.put(CLIENT_SETTING_JWS_SIG_ALG, algorithm);
        if (!ClientTokenForms.isHmac(algorithm)) {
            return;
        }
        if (type == ClientType.PUBLIC) {
            throw invalid("公共客户端无处保管对称密钥，不能用 HMAC 签名");
        }
        if (algorithm.equals(oldAlg) && str(base, CLIENT_SETTING_JWS_SECRET_KEY) != null) {
            copy(base, settings, CLIENT_SETTING_JWS_SECRET_KEY, CLIENT_SETTING_JWS_SECRET_KID_KEY);
            return;
        }
        // 密钥长度由签名算法决定，注册设置中只写入封装结果和新版本标识。
        out.setJwsSecret(ClientTokenForms.randomAlnum(ClientTokenForms.jwsSecretBytes(algorithm)));
        sealInto(settings, out.getJwsSecret(), CLIENT_SETTING_JWS_SECRET_KEY, CLIENT_SETTING_JWS_SECRET_KID_KEY);
    }

    /** 非对称加密使用对方公钥。对称加密按密钥管理算法和内容加密算法判断能否复用原密钥。 */
    private void applyJwe(ClientType type, ClientSettings base, ClientAdminRequest req, Map<String, Object> settings,
                          ClientSecrets out) {
        // 记录原密钥管理算法，切换算法时不能直接复用原对称密钥。
        String oldAlg = str(base, CLIENT_SETTING_JWE_KEY_ALG_KEY);
        // dir 模式还要比较原内容加密算法，判断是否需要换密钥。
        String oldEnc = str(base, CLIENT_SETTING_JWE_ENC_METHOD_KEY);
        // 密钥管理算法只能来自本次请求或已有设置。
        String keyAlg = firstText(req.getJweKeyAlg(), oldAlg, null);
        // 内容加密算法两处都未配置时使用默认值，再校验算法组合。
        String enc = firstText(req.getJweEncMethod(), oldEnc, ClientTokenForms.DEFAULT_ENC);
        // 使用本次合并后的公钥地址，不能在清空时回退到旧地址。
        ClientTokenForms.checkJwe(keyAlg, enc, base.getJwkSetUrl());
        settings.put(CLIENT_SETTING_JWE_KEY_ALG_KEY, keyAlg);
        settings.put(CLIENT_SETTING_JWE_ENC_METHOD_KEY, enc);
        if (!ClientTokenForms.isSymmetricJwe(keyAlg)) {
            return;
        }
        if (type == ClientType.PUBLIC) {
            throw invalid("公共客户端无处保管对称密钥，不能用对称 JWE");
        }
        // dir 直接使用内容加密密钥，切换 enc 需要换密钥。其他对称方式只按 keyAlg 判断。
        boolean compatible = keyAlg.equals(oldAlg) && (!"dir".equals(keyAlg) || enc.equals(oldEnc));
        if (compatible && str(base, CLIENT_SETTING_JWE_SECRET_KEY) != null) {
            copy(base, settings, CLIENT_SETTING_JWE_SECRET_KEY, CLIENT_SETTING_JWE_SECRET_KID_KEY);
            return;
        }
        // 本次生成的明文只通过创建或更新结果返回，配置中存放封装后的值。
        out.setJweSecret(ClientTokenForms.randomAlnum(ClientTokenForms.jweSecretBytes(keyAlg, enc)));
        sealInto(settings, out.getJweSecret(), CLIENT_SETTING_JWE_SECRET_KEY, CLIENT_SETTING_JWE_SECRET_KID_KEY);
    }

    /** 复用原摘要时一并保留其过期时间。仅缺少摘要时生成不带旧期限的新密钥。 */
    private void applyClientSecret(RegisteredClient.Builder client, RegisteredClient existing, ClientSecrets out) {
        if (existing != null && StringUtils.hasText(existing.getClientSecret())) {
            client.clientSecret(existing.getClientSecret()).clientSecretExpiresAt(existing.getClientSecretExpiresAt());
            return;
        }
        out.setClientSecret(newClientSecret());
        client.clientSecret(passwordEncoder.encode(out.getClientSecret()));
    }

    /** 封装新密钥并分配新的版本标识，供管理端核对当前密钥版本。 */
    void sealInto(Map<String, Object> s, String plain, String secretKey, String kidKey) {
        s.put(secretKey, sealer.seal(plain));
        s.put(kidKey, UUID.randomUUID().toString());
    }

    /** 创建、切换认证方式和主动重置共用相同的客户端密钥生成规则。 */
    static String newClientSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 兼容旧设置中只有密文、尚无版本标识的记录。 */
    private static void copy(ClientSettings old, Map<String, Object> s, String... keys) {
        for (String k : keys) {
            String v = str(old, k);
            if (v != null) {
                s.put(k, v);
            }
        }
    }

    static String str(ClientSettings cs, String key) {
        if (cs == null) {
            return null;
        }
        Object v = cs.getSetting(key);
        return v instanceof String t && StringUtils.hasText(t) ? t : null;
    }

    /**
     * 请求给了就按请求（只许可选项 + 这一行库内本来就有的值），没给就原样沿用库内值。
     * 老行里的非常规值（旧页面写进去的）因此既不会被静默删掉，也不会挡住保存。
     */
    private static Set<String> choose(Collection<String> fromReq, Collection<String> fromDb,
                                      Set<String> choices, String error) {
        if (fromReq == null) {
            return fromDb == null ? new LinkedHashSet<>() : new LinkedHashSet<>(fromDb);
        }
        Set<String> ok = new LinkedHashSet<>(choices);
        if (fromDb != null) {
            ok.addAll(fromDb);
        }
        for (String v : fromReq) {
            if (!ok.contains(v)) {
                throw invalid(error + choices + "（收到 " + v + "）");
            }
        }
        return new LinkedHashSet<>(fromReq);
    }

    private static Set<String> pick(Set<String> fromReq, Set<String> fromDb) {
        if (fromReq != null) {
            return new LinkedHashSet<>(fromReq);
        }
        return fromDb == null ? Set.of() : new LinkedHashSet<>(fromDb);
    }

    private static Duration ttl(Long fromReq, Duration fromDb, long defaultSeconds) {
        if (fromReq != null) {
            return Duration.ofSeconds(fromReq);
        }
        return fromDb != null ? fromDb : Duration.ofSeconds(defaultSeconds);
    }

    private static String firstText(String a, String b, String c) {
        return StringUtils.hasText(a) ? a : StringUtils.hasText(b) ? b : c;
    }
}
