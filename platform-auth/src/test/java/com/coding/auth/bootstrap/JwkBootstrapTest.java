package com.coding.auth.bootstrap;

import com.nimbusds.jose.jwk.RSAKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证并发启动和重启场景下密钥的初始化与复用。 */
class JwkBootstrapTest {

    private JdbcTemplate db;

    @BeforeEach
    void emptyKeyStore() {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("""
                CREATE TABLE oauth2_jwk (
                    id VARCHAR(64) PRIMARY KEY, kid VARCHAR(128) NOT NULL UNIQUE,
                    kty VARCHAR(20), `use` VARCHAR(10), alg VARCHAR(50), jwk_json CLOB,
                    status VARCHAR(20) DEFAULT 'ENABLED', priority INT DEFAULT 100
                )
                """);
    }

    private void startAuth() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(JdbcTemplate.class, () -> db);
            context.scan("com.coding.auth.bootstrap");
            context.refresh();
        }
    }

    @Test
    void concurrentStartsPublishOnePairAndRestartKeepsItsKeyMaterial() throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-JwkBootstrapTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<Object> first = pool.submit(() -> { start.await(); startAuth(); return null; });
            Future<Object> second = pool.submit(() -> { start.await(); startAuth(); return null; });
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM oauth2_jwk", Integer.class)).isEqualTo(2);
        RSAKey signing = key("sig");
        RSAKey encryption = key("enc");
        assertThat(signing.getAlgorithm().getName()).isEqualTo("RS256");
        assertThat(encryption.getAlgorithm().getName()).isEqualTo("RSA-OAEP-256");
        assertThat(signing.isPrivate() && encryption.isPrivate()).isTrue();
        assertThat(signing.getModulus().equals(encryption.getModulus())).isFalse();
        startAuth();
        assertThat(key("sig").computeThumbprint()).isEqualTo(signing.computeThumbprint());
        assertThat(key("enc").computeThumbprint()).isEqualTo(encryption.computeThumbprint());
    }

    @Test
    void existingInstallationKeepsItsKeySelection() {
        db.update("INSERT INTO oauth2_jwk (id, kid, status) VALUES ('legacy', 'legacy', 'DISABLED')");
        startAuth();
        assertThat(db.queryForList("SELECT kid FROM oauth2_jwk", String.class)).containsExactly("legacy");
    }

    private RSAKey key(String use) throws Exception {
        return RSAKey.parse(db.queryForObject(
                "SELECT jwk_json FROM oauth2_jwk WHERE `use` = ? AND status = 'ENABLED'", String.class, use));
    }
}
