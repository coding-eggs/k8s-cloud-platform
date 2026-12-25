package com.coding.auth.config;


import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 定义客户端扩展配置中令牌类型和密钥地址等属性的键名。 */
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class CustomClientSetting {

    public static String CUSTOM_SETTING_KEY = "custom.client.setting";

    //jwt类型 可选 JWE / JWS, 默认是JWS
    public static String CLIENT_SETTING_JWT_TYPE_KEY = "oauth2.jwt.type";

    //客户端提供的jwk url ，只有在 jwe模式需要客户端提供
    public static String CLIENT_SETTING_JWK_URL_KEY = "oauth2.jwe.jwk-url";

    //客户端需要jwe签发token时需要客户端提供的 key管理算法
    public static String CLIENT_SETTING_JWE_KEY_ALG_KEY = "oauth2.jwe.key-alg";

    //客户端提供的 内容加密算法
    public static String CLIENT_SETTING_JWE_ENC_METHOD_KEY = "oauth2.jwe.enc-method";

    // 外部客户端的 JWE 密钥由服务端加密后存入此配置项。
    public static String CLIENT_SETTING_JWE_SECRET_KEY = "oauth2.jwe.secret";
    // 服务端写入新 JWE 密钥时生成新的 UUID 作为 kid。
    public static String CLIENT_SETTING_JWE_SECRET_KID_KEY = "oauth2.jwe.secret.key-id";

    //jws签名算法，只有对称加密时才由客户端指定
    public static String CLIENT_SETTING_JWS_SIG_ALG = "oauth2.jws.alg";

    // 外部客户端的 JWS 对称密钥由服务端加密后存入此配置项。
    public static String CLIENT_SETTING_JWS_SECRET_KEY = "oauth2.jws.secret";
    // 重置 JWS 密钥时一并更新 kid，保留其他客户端设置。
    public static String CLIENT_SETTING_JWS_SECRET_KID_KEY = "oauth2.jws.secret.key-id";



    private String jwtType;

    private String jweJwkUrl;

    private String jweKeyAlg;

    private String jweEncMethod;

    private String jweSecret;

    private String jweSecretKeyId;

    private String jwsSigAlg;

    private String jwsSecret;

    private String jwsSecretKeyId;

}
