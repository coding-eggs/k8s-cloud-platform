package com.coding.platformapi.services;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 验证告警网关注册信息与访问范围的核对。 */
class AlertGatewayTest {
    @Test void onlyRegisteredGatewayCanReceiveCredentials() {
        String gateway = "https://gateway.example/api/alert/webhook";
        String second = "http://gateway:8090/api/alert/webhook";
        String old = "http://platform-api:8081/api/alert/webhook";
        assertThat(AlertGateway.resolve(gateway, null, old)).isEqualTo(gateway);
        assertThat(AlertGateway.resolve(gateway + "," + second, null, second)).isEqualTo(second);
        assertThatThrownBy(() -> AlertGateway.resolve(gateway, old, null)).hasMessageContaining("请选择");
        assertThatThrownBy(() -> AlertGateway.resolve("", null, old)).hasMessageContaining("ALERT_GATEWAY_URLS");
        assertThatThrownBy(() -> AlertGateway.endpoints(gateway + "?key=x")).hasMessageContaining("路径");
    }
}
