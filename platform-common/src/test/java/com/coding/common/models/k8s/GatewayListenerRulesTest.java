package com.coding.common.models.k8s;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** API 表单与执行面共用的协议、域名和证书规则。 */
class GatewayListenerRulesTest {

    private static GatewayListenerDTO listener(String name, String protocol, String host) {
        GatewayListenerDTO listener = new GatewayListenerDTO();
        listener.setName(name);
        listener.setProtocol(protocol);
        listener.setPort(443);
        listener.setHostname(host);
        return listener;
    }

    @Test
    void defaultModesAndNonTlsFieldsAreNormalized() {
        GatewayListenerDTO tls = listener("tls", "tls", null);
        tls.setTlsSecret("stale");
        GatewayListenerDTO https = listener("https", "https", " Registry.Example.Org ");
        https.setTlsSecret("registry-cert");
        GatewayListenerDTO http = listener("http", "http", null);
        http.setPort(80);
        http.setTlsSecret("stale");
        http.setTlsMode("Terminate");
        GatewayListenerRules.validate(List.of(tls, https, http), false);
        assertThat(tls.getTlsMode()).isEqualTo("Passthrough");
        assertThat(tls.getTlsSecret()).isNull();
        assertThat(https.getTlsMode()).isEqualTo("Terminate");
        assertThat(https.getHostname()).isEqualTo("registry.example.org");
        assertThat(http.getTlsMode()).isNull();
        assertThat(http.getTlsSecret()).isNull();
    }

    @Test
    void duplicateNamesAndIndistinctBindingsFailBeforeMergingByName() {
        GatewayListenerDTO first = listener("main", "HTTP", "web.example.org");
        GatewayListenerDTO duplicate = listener("main", "HTTP", "other.example.org");
        assertThatThrownBy(() -> GatewayListenerRules.validate(List.of(first, duplicate), false))
                .isInstanceOf(CloudPlatformException.class);
        duplicate.setName("second");
        GatewayListenerRules.validate(List.of(first, duplicate), false);
        duplicate.setHostname(" WEB.EXAMPLE.ORG ");
        assertThatThrownBy(() -> GatewayListenerRules.validate(List.of(first, duplicate), false))
                .isInstanceOf(CloudPlatformException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UDP", "TCP", "UNKNOWN"})
    void unsupportedProtocolsAndTransportHostnamesAreRejected(String protocol) {
        GatewayListenerDTO bad = listener("endpoint", protocol, "web.example.org");
        assertThatThrownBy(() -> GatewayListenerRules.validate(List.of(bad), false))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void tlsCannotTerminateWithoutASecretOrWithAnUnknownMode() {
        GatewayListenerDTO tls = listener("tls", "TLS", null);
        tls.setTlsMode("Terminate");
        assertThatThrownBy(() -> GatewayListenerRules.validate(List.of(tls), false))
                .isInstanceOf(CloudPlatformException.class);
        tls.setTlsMode("unknown");
        assertThatThrownBy(() -> GatewayListenerRules.validate(List.of(tls), false))
                .isInstanceOf(CloudPlatformException.class);
    }
}
