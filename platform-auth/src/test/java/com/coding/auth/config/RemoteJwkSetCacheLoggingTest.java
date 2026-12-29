package com.coding.auth.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 远程密钥集按原地址区分缓存，日志和向上抛出的失败提示都省略完整地址。 */
@ExtendWith(OutputCaptureExtension.class)
class RemoteJwkSetCacheLoggingTest {
    @Test
    void remoteKeyFailureDoesNotIncludeUrlOrResponse(CapturedOutput output) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/keys", exchange -> {
            byte[] body = "r12-private-upstream".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            try (exchange) {
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            RemoteJwkSetCache cache = new RemoteJwkSetCache();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/keys?ref=r12-private-query";
            cache.evictCache(url);
            assertThatThrownBy(() -> cache.getJwkSet(url)).isInstanceOfSatisfying(RuntimeException.class, failure -> {
                assertThat(failure.getMessage()).contains("JWK").doesNotContain("r12-private");
                assertThat(failure.getCause()).isNotNull();
            });
            assertThat(output.getAll()).contains("JWK").doesNotContain("127.0.0.1", "r12-private");
        } finally {
            server.stop(0);
        }
    }
}
