package com.coding.auth.client;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.Instant;
import java.util.Set;

/** 客户端详情 —— 绝不含任何密钥材料（明文、密文、哈希都不给），只有「有没有」与 kid */
@Schema(description = "OAuth 客户端配置与密钥状态，不包含密钥内容")
@Data
public class ClientAdminView {

    @Schema(description = "客户端注册记录主键")
    private String id;
    @Schema(description = "OAuth 客户端标识")
    private String clientId;
    @Schema(description = "客户端名称")
    private String clientName;
    @Schema(description = "客户端类型")
    private ClientType type;
    @Schema(description = "是否为内置客户端")
    private boolean builtin;
    @Schema(description = "是否启用")
    private boolean enabled;
    @Schema(description = "授权方式")
    private Set<String> grantTypes;
    @Schema(description = "客户端认证方式")
    private Set<String> clientAuthenticationMethods;
    @Schema(description = "授权范围")
    private Set<String> scopes;
    @Schema(description = "授权回调地址列表")
    private Set<String> redirectUris;
    @Schema(description = "注销后重定向地址列表")
    private Set<String> postLogoutRedirectUris;
    @Schema(description = "是否要求 PKCE")
    private boolean requireProofKey;
    @Schema(description = "是否要求用户确认授权")
    private boolean requireAuthorizationConsent;
    /** 访问令牌有效期，单位为秒。 */
    @Schema(description = "访问令牌有效期，单位为秒")
    private long accessTokenTimeToLive;
    /** 刷新令牌有效期，单位为秒。令牌设置中没有该时长时保留 null。 */
    @Schema(description = "刷新令牌有效期，单位为秒")
    private Long refreshTokenTimeToLive;
    @Schema(description = "JWT 类型")
    private String jwtType;
    @Schema(description = "JWS 签名算法")
    private String jwsSigAlg;
    @Schema(description = "JWE 密钥管理算法")
    private String jweKeyAlg;
    @Schema(description = "JWE 内容加密算法")
    private String jweEncMethod;
    @Schema(description = "JWE 密钥集地址")
    private String jweJwkUrl;
    /** 仅表示注册记录中有非空客户端密钥，不能据此判断允许哪些客户端认证方式。 */
    @Schema(description = "仅表示注册记录中有非空客户端密钥，不能据此判断允许哪些客户端认证方式")
    private boolean hasClientSecret;
    @Schema(description = "是否已配置 JWS 密钥")
    private boolean hasJwsSecret;
    @Schema(description = "是否已配置 JWE 密钥")
    private boolean hasJweSecret;
    /** 标识当前 JWS 对称密钥的版本，重置该密钥时更新。 */
    @Schema(description = "标识当前 JWS 对称密钥的版本，重置该密钥时更新")
    private String jwsSecretKid;
    /** 标识客户端 JWE 密钥的版本。封装存储密钥时使用的平台 JWK 标识另写在密文头部。 */
    @Schema(description = "标识客户端 JWE 密钥的版本")
    private String jweSecretKid;
    @Schema(description = "客户端标识签发时间")
    private Instant clientIdIssuedAt;
}
