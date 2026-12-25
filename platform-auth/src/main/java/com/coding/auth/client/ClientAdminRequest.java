package com.coding.auth.client;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Set;

/**
 * 内部接口的创建 / 更新请求（platform-api 原样转发）。
 *
 * <p>刻意没有 builtin / enabled / 任何密钥字段：内置标记只由迁移打，启用只经 enable 接口，
 * 对称密钥一律由 auth 生成。
 */
@Schema(description = "OAuth 客户端创建或更新请求")
@Data
public class ClientAdminRequest {

    /** 更新时必填 */
    @Schema(description = "客户端注册记录主键，更新时必填")
    private String id;
    /** 创建时可空（生成 ext- 前缀）；更新时忽略 */
    @Schema(description = "创建时可空（生成 ext- 前缀）；更新时忽略")
    private String clientId;
    @Schema(description = "客户端名称")
    private String clientName;
    /** 创建时必填；更新时忽略 */
    @Schema(description = "创建时必填；更新时忽略")
    private ClientType type;
    /** 更新外部客户端时，省略此字段会沿用已有授权方式，显式传空集合会被拒绝。 */
    @Schema(description = "更新外部客户端时，省略此字段会沿用已有授权方式，显式传空集合会被拒绝")
    private Set<String> grantTypes;
    /** client_secret_basic / client_secret_post / private_key_jwt / none；机密客户端至少一种非 none */
    @Schema(description = "client_secret_basic / client_secret_post / private_key_jwt / none；机密客户端至少一种非 none")
    private Set<String> clientAuthenticationMethods;
    /** 外部客户端可保留原来已登记的范围，新增范围必须在平台目录中。 */
    @Schema(description = "外部客户端可保留原来已登记的范围，新增范围必须在平台目录中")
    private Set<String> scopes;
    @Schema(description = "授权回调地址列表")
    private Set<String> redirectUris;
    @Schema(description = "注销后重定向地址列表")
    private Set<String> postLogoutRedirectUris;
    /** 启用授权码时是否强制 PKCE；公共客户端恒为 true */
    @Schema(description = "启用授权码时是否强制 PKCE；公共客户端恒为 true")
    private Boolean requireProofKey;
    /** 外部客户端创建时默认要求确认，更新时未指定则沿用原设置。 */
    @Schema(description = "外部客户端创建时默认要求确认，更新时未指定则沿用原设置")
    private Boolean requireAuthorizationConsent;
    /** 秒 */
    @Schema(description = "访问令牌有效期（秒）")
    private Long accessTokenTimeToLive;
    /** 秒 */
    @Schema(description = "刷新令牌有效期（秒）")
    private Long refreshTokenTimeToLive;
    /** JWS | JWE */
    @Schema(description = "JWT类型（JWS | JWE）")
    private String jwtType;
    @Schema(description = "JWS 签名算法")
    private String jwsSigAlg;
    @Schema(description = "JWE 密钥管理算法")
    private String jweKeyAlg;
    @Schema(description = "JWE 内容加密算法")
    private String jweEncMethod;
    /** 对方的 JWK Set 地址：private_key_jwt 认证与非对称 JWE 共用 */
    @Schema(description = "对方的 JWK Set 地址：private_key_jwt 认证与非对称 JWE 共用")
    private String jweJwkUrl;
}
