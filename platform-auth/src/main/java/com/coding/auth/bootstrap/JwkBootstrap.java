package com.coding.auth.bootstrap;

import com.coding.common.utils.KeyGenerator;
import com.nimbusds.jose.JOSEException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** 首次安装时生成本站自己的 OAuth 密钥，供内置客户端签名与客户端密钥加密使用。 */
@Component
public class JwkBootstrap implements InitializingBean {

    private final JdbcTemplate db;

    public JwkBootstrap(JdbcTemplate db) {
        this.db = db;
    }

    /**
     * 在初始化阶段核对令牌签发所需的密钥记录。
     *
     * @throws JOSEException 令牌加解密或签名处理失败
     */
    @Override
    public void afterPropertiesSet() throws JOSEException {
        // 只初始化空表。已有任意一条记录就跳过，不在启动时补齐缺少的密钥类型。
        if (Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM oauth2_jwk)", Boolean.class))) {
            return;
        }
        String signingKid = UUID.randomUUID().toString();
        String encryptionKid = UUID.randomUUID().toString();
        String signingKey = KeyGenerator.generateSigningKey("RS256", null, signingKid);
        String encryptionKey = KeyGenerator.generateEncryptionKey("RSA-OAEP-256", encryptionKid, null);

        // 同一条 InnoDB 语句提交整对密钥。多个副本同时发现空表时由固定主键仲裁，
        // 后到的副本保留先写入的 kid 和密钥材料；不同安装的 kid 和材料独立随机生成。
        db.update("""
                INSERT INTO oauth2_jwk (id, kid, kty, `use`, alg, jwk_json)
                VALUES ('bootstrap-signing', ?, 'RSA', 'sig', 'RS256', ?),
                       ('bootstrap-encryption', ?, 'RSA', 'enc', 'RSA-OAEP-256', ?)
                ON DUPLICATE KEY UPDATE id = oauth2_jwk.id
                """, signingKid, signingKey, encryptionKid, encryptionKey);
    }
}
