package com.coding.auth.client;

import lombok.Data;

import java.time.Instant;
import java.util.Set;

/** 客户端详情 —— 绝不含任何密钥材料（明文、密文、哈希都不给），只有「有没有」与 kid */
@Data
public class ClientAdminView {

    private String id;
    private String clientId;
    private String clientName;
    private ClientType type;
    private boolean builtin;
    private boolean enabled;
    private Set<String> grantTypes;
    private Set<String> clientAuthenticationMethods;
    private Set<String> scopes;
    private Set<String> redirectUris;
    private Set<String> postLogoutRedirectUris;
    private boolean requireProofKey;
    private boolean requireAuthorizationConsent;
    /** 访问令牌有效期，单位为秒。 */
    private long accessTokenTimeToLive;
    /** 刷新令牌有效期，单位为秒。令牌设置中没有该时长时保留 null。 */
    private Long refreshTokenTimeToLive;
    private String jwtType;
    private String jwsSigAlg;
    private String jweKeyAlg;
    private String jweEncMethod;
    private String jweJwkUrl;
    /** 仅表示注册记录中有非空客户端密钥，不能据此判断允许哪些客户端认证方式。 */
    private boolean hasClientSecret;
    private boolean hasJwsSecret;
    private boolean hasJweSecret;
    /** 标识当前 JWS 对称密钥的版本，重置该密钥时更新。 */
    private String jwsSecretKid;
    /** 标识客户端 JWE 密钥的版本。封装存储密钥时使用的平台 JWK 标识另写在密文头部。 */
    private String jweSecretKid;
    private Instant clientIdIssuedAt;
}
