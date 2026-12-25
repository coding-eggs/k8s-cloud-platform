package com.coding.auth.config;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证首次登录凭据与常规口令的匹配条件。 */
class InitialAdminPasswordEncoderTest {
    @Test
    void firstLoginAcceptsOnlyTheInstallTokenAndUpgradesToBcrypt() throws Exception {
        InitialAdminPasswordEncoder encoder = new InitialAdminPasswordEncoder(new BCryptPasswordEncoder(4));
        String token = "f0".repeat(32);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        String initial = "{install-token}" + HexFormat.of().formatHex(digest);
        assertThat(encoder.matches(token, initial)).isTrue();
        assertThat(encoder.matches("a".repeat(64), initial)).isFalse();
        assertThat(encoder.matches(token, "{install-token}invalid")).isFalse();
        assertThat(encoder.upgradeEncoding(initial)).isTrue();
        String upgraded = encoder.encode(token);
        assertThat(encoder.matches(token, upgraded)).isTrue();
        assertThat(encoder.upgradeEncoding(upgraded)).isFalse();
    }
}
