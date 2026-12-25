package com.coding.platformapi.configs;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/** 绑定资源服务器的令牌类型、受众和 JWS、JWE 配置。 */
@Data
@Configuration
@ConfigurationProperties(prefix = "spring.security.oauth2.resourceserver.jwt")
public class OAuth2JwtProperties {

    private String type;

    /** 允许的 aud（平台自有客户端的 client_id）。由 ResourceServerConfig 显式装进校验器；为空拒启。 */
    private List<String> audiences;

    private Secret jws;

    private Secret jwe;


    /** 令牌密钥及其配套的算法设置。 */
    @Data
    public static class Secret {
        private String secret;

        private String secretAlg;

        private String encMethod;
    }


}
