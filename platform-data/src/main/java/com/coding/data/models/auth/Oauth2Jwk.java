package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * oauth2_jwk
 */
@Schema(description = "OAuth 2.0 使用的 JSON Web 密钥信息")
@Data
public class Oauth2Jwk implements Serializable {
    /**
     * 主键
     */
    @Schema(description = "主键")
    private String id;

    /**
     * Key ID（必须与 JWK 内 kid 一致）
     */
    @Schema(description = "Key ID（必须与 JWK 内 kid 一致）")
    private String kid;

    /**
     * Key Type：RSA / EC / OKP
     */
    @Schema(description = "密钥类型（Key Type：RSA / EC / OKP）")
    private String kty;

    /**
     * sig / enc
     */
    @Schema(description = "密钥用途（sig / enc）")
    private String use;

    /**
     * 算法，如 RS256 / ES256 / RSA-OAEP-256
     */
    @Schema(description = "算法，如 RS256 / ES256 / RSA-OAEP-256")
    private String alg;

    /**
     * 曲线（EC/OKP）
     */
    @Schema(description = "曲线（EC/OKP）")
    private String crv;

    /**
     * 完整 JWK JSON（建议仅存私钥，需加密）
     */
    @Schema(description = "完整 JWK JSON（建议仅存私钥，需加密）")
    private String jwkJson;

    /**
     * ENABLED / DISABLED / EXPIRED
     */
    @Schema(description = "状态（ENABLED / DISABLED / EXPIRED）")
    private String status;

    /**
     * 生效时间
     */
    @Schema(description = "生效时间")
    private Date validFrom;

    /**
     * 失效时间
     */
    @Schema(description = "失效时间")
    private Date validUntil;

    /**
     * 优先级（越小越优先）
     */
    @Schema(description = "优先级（越小越优先）")
    private Integer priority;

    @Schema(description = "创建时间")
    private Date createdAt;

    @Schema(description = "更新时间")
    private Date updatedAt;

}