package com.coding.auth.client;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Set;

/**
 * OAuth 客户端创建和更新请求，由网关转发至 AUTH 的客户端管理接口。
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
    /** 更新时未传沿用原值。机密客户端显式传空集合或仅传 none 均拒绝。 */
    @Schema(description = "客户端认证方式，支持 client_secret_basic、client_secret_post、private_key_jwt 和 none。"
            + "创建时省略则公共客户端默认 none，机密客户端默认 client_secret_basic。"
            + "更新时省略则沿用原值，机密客户端至少选择一种非 none 的方式")
    private Set<String> clientAuthenticationMethods;
    /** 外部客户端可保留原来已登记的范围，新增范围必须在平台目录中。 */
    @Schema(description = "外部客户端可保留原来已登记的范围，新增范围必须在平台目录中")
    private Set<String> scopes;
    @Schema(description = "授权回调地址列表")
    private Set<String> redirectUris;
    @Schema(description = "注销后重定向地址列表")
    private Set<String> postLogoutRedirectUris;
    /** 仅用于授权码模式。公共客户端开启授权码时自动启用 PKCE，显式关闭会被拒绝。 */
    @Schema(description = "启用授权码时是否强制 PKCE，公共客户端省略时自动开启，不允许显式关闭")
    private Boolean requireProofKey;
    /** 外部客户端创建时默认要求确认，更新时未指定则沿用原设置。 */
    @Schema(description = "外部客户端创建时默认要求确认，更新时未指定则沿用原设置")
    private Boolean requireAuthorizationConsent;
    /** 外部客户端更新时省略则保留原时长。 */
    @Schema(description = "访问令牌有效期（秒），外部客户端范围为 60 至 86400，更新时省略则保留原时长")
    private Long accessTokenTimeToLive;
    /** 外部客户端更新时省略则保留原时长。 */
    @Schema(description = "刷新令牌有效期（秒），外部客户端至少 300，更新时省略则保留原时长")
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
    /** 私钥认证与非对称 JWE 共用该地址。更新时省略或传 null 表示保留，显式空白表示清除。 */
    @Schema(description = "对方的 JWK Set 地址，private_key_jwt 认证或非对称 JWE 仍在使用时必填。"
            + "更新时省略或传 null 沿用已有地址，传空字符串或空白可清除不再使用的地址")
    private String jweJwkUrl;
}
