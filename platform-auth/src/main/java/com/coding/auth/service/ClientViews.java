package com.coding.auth.service;

import com.coding.auth.client.ClientAdminView;
import com.coding.auth.client.ClientType;
import com.coding.auth.client.PlatformClientSettings;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.util.StringUtils;

import java.util.LinkedHashSet;
import java.util.stream.Collectors;

import static com.coding.auth.config.CustomClientSetting.*;

/** RegisteredClient → 管理视图。只给「有没有密钥」，不给任何密钥材料 */
final class ClientViews {

    private ClientViews() {
    }

    /** 只登记 none 的客户端按公共类型展示，同时登记其他认证方式时按机密类型展示。 */
    static ClientType typeOf(RegisteredClient c) {
        boolean secretAuth = c.getClientAuthenticationMethods().stream()
                .anyMatch(m -> !ClientAuthenticationMethod.NONE.equals(m));
        return secretAuth ? ClientType.CONFIDENTIAL : ClientType.PUBLIC;
    }

    static ClientAdminView toView(RegisteredClient c) {
        ClientSettings cs = c.getClientSettings();
        TokenSettings ts = c.getTokenSettings();
        ClientAdminView v = new ClientAdminView();
        v.setId(c.getId());
        v.setClientId(c.getClientId());
        v.setClientName(c.getClientName());
        // 只要有一种认证方式不是 none，就按机密客户端展示。
        v.setType(typeOf(c));
        // 内置身份仅取自客户端设置中的布尔标志，不根据名称或授权类型推断。
        v.setBuiltin(PlatformClientSettings.isBuiltin(c));
        // 未设置启用标志时按启用展示，显式配置后仅布尔值 true 表示启用。
        v.setEnabled(PlatformClientSettings.isEnabled(c));
        v.setGrantTypes(c.getAuthorizationGrantTypes().stream().map(AuthorizationGrantType::getValue)
                .collect(Collectors.toCollection(LinkedHashSet::new)));
        v.setClientAuthenticationMethods(c.getClientAuthenticationMethods().stream().map(ClientAuthenticationMethod::getValue)
                .collect(Collectors.toCollection(LinkedHashSet::new)));
        v.setScopes(new LinkedHashSet<>(c.getScopes()));
        v.setRedirectUris(new LinkedHashSet<>(c.getRedirectUris()));
        v.setPostLogoutRedirectUris(new LinkedHashSet<>(c.getPostLogoutRedirectUris()));
        v.setRequireProofKey(cs.isRequireProofKey());
        v.setRequireAuthorizationConsent(cs.isRequireAuthorizationConsent());
        v.setAccessTokenTimeToLive(ts.getAccessTokenTimeToLive().toSeconds());
        v.setRefreshTokenTimeToLive(ts.getRefreshTokenTimeToLive() != null ? ts.getRefreshTokenTimeToLive().toSeconds() : null);
        // 未配置令牌类型或签名算法时，管理视图显示默认值，不回写客户端配置。
        v.setJwtType(StringUtils.hasText(cs.getSetting(CLIENT_SETTING_JWT_TYPE_KEY))
                ? cs.getSetting(CLIENT_SETTING_JWT_TYPE_KEY) : ClientTokenForms.JWS);
        v.setJwsSigAlg(StringUtils.hasText(cs.getSetting(CLIENT_SETTING_JWS_SIG_ALG))
                ? cs.getSetting(CLIENT_SETTING_JWS_SIG_ALG) : ClientTokenForms.DEFAULT_JWS_ALG);
        v.setJweKeyAlg(cs.getSetting(CLIENT_SETTING_JWE_KEY_ALG_KEY));
        v.setJweEncMethod(cs.getSetting(CLIENT_SETTING_JWE_ENC_METHOD_KEY));
        v.setJweJwkUrl(cs.getJwkSetUrl());
        // 管理视图只返回密钥是否存在以及对应的 kid。
        v.setHasClientSecret(StringUtils.hasText(c.getClientSecret()));
        v.setHasJwsSecret(StringUtils.hasText(cs.getSetting(CLIENT_SETTING_JWS_SECRET_KEY)));
        v.setHasJweSecret(StringUtils.hasText(cs.getSetting(CLIENT_SETTING_JWE_SECRET_KEY)));
        v.setJwsSecretKid(cs.getSetting(CLIENT_SETTING_JWS_SECRET_KID_KEY));
        v.setJweSecretKid(cs.getSetting(CLIENT_SETTING_JWE_SECRET_KID_KEY));
        v.setClientIdIssuedAt(c.getClientIdIssuedAt());
        return v;
    }
}
