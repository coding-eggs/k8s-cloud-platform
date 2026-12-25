package com.coding.k8sserver.components;

import io.fabric8.kubernetes.api.model.Secret;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证 Harbor 所需密钥的组成和格式。 */
class HarborSecretObjectsTest {

    @Test
    void buildsBothKeysWithTheRequiredLengths() {
        Secret secret = HarborSecretObjects.build("harbor", "platform-harbor-secrets");
        Map<String, String> data = secret.getStringData();
        assertThat(data).containsKeys(HarborSecretObjects.ADMIN_PASSWORD_KEY,
                HarborSecretObjects.SECRET_KEY);
        assertThat(data.get(HarborSecretObjects.SECRET_KEY)).hasSize(16);
        assertThat(data.get(HarborSecretObjects.ADMIN_PASSWORD_KEY).length()).isGreaterThanOrEqualTo(24);
    }

    @Test
    void hasAllKeysIsFalseWhenEitherKeyIsMissingOrBlank() {
        assertThat(HarborSecretObjects.hasAllKeys(Map.of(
                HarborSecretObjects.ADMIN_PASSWORD_KEY, "x",
                HarborSecretObjects.SECRET_KEY, "0123456789abcdef"))).isTrue();
        assertThat(HarborSecretObjects.hasAllKeys(Map.of(
                HarborSecretObjects.ADMIN_PASSWORD_KEY, "x"))).isFalse();
        assertThat(HarborSecretObjects.hasAllKeys(Map.of(
                HarborSecretObjects.ADMIN_PASSWORD_KEY, " ",
                HarborSecretObjects.SECRET_KEY, "0123456789abcdef"))).isFalse();
        assertThat(HarborSecretObjects.hasAllKeys(null)).isFalse();
    }

    @Test
    void secretKeyIsAlwaysSixteenChars() {
        for (int i = 0; i < 50; i++) {
            assertThat(HarborSecretObjects.randomSecretKey()).hasSize(16);
        }
    }
}
