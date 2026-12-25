package com.coding.gateway.docs;

import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.gateway.support.UpstreamStub;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证文档分组、路径重写及匿名访问边界。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "platform.gateway.docs-enabled=true")
class GatewayDocsIT {
    static final UpstreamStub API = new UpstreamStub("""
            {"openapi":"3.0.1","servers":[{"url":"http://private/api"}],
             "paths":{"/pods/{name}":{"get":{"operationId":"pod"}}}}
            """);
    static final UpstreamStub AUTH = new UpstreamStub("""
            {"openapi":"3.0.1","paths":{"/internal/clients/list":{},"/internal/jwk/generate":{},
            "/internal/private":{},"/session/keepalive":{}}}
            """);

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry r) {
        r.add("API_URL", API::baseUrl);
        r.add("AUTH_URL", AUTH::baseUrl);
    }

    @AfterAll
    static void stop() {
        API.close();
        AUTH.close();
    }

    @MockitoBean PlatformPermissionMapper permissionMapper;
    @LocalServerPort int port;
    WebTestClient client;

    @BeforeEach
    void setUp() {
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }

    @Test
    void servesKnife4jAndOnlyTwoGroups() {
        String html = client.get().uri("/doc.html").exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        Matcher script = Pattern.compile("webjars/js/app[.\\w-]+\\.js").matcher(html);
        assertThat(script.find()).isTrue();
        client.get().uri("/" + script.group()).exchange().expectStatus().isOk()
                .returnResult(byte[].class).getResponseBody().then().block();
        client.get().uri("/v3/api-docs/swagger-config").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.urls.length()").isEqualTo(2)
                .jsonPath("$.urls[0].url").isEqualTo("/v3/api-docs/platform-api")
                .jsonPath("$.urls[1].url").isEqualTo("/v3/api-docs/platform-auth");
    }

    @Test
    void rewritesPublicPathsAndFetchesOnlyTheFixedDocuments() throws Exception {
        client.get().uri("/v3/api-docs/platform-api?ignored=1").header("Authorization", "Bearer stale")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.servers[0].url").isEqualTo("/")
                .jsonPath("$.paths['/api/pods/{name}'].get.operationId").isEqualTo("pod");
        UpstreamStub.Received request = API.take();
        assertThat(request.uri()).isEqualTo("/api/v3/api-docs");
        assertThat(request.authorization()).isNull();
        client.get().uri("/v3/api-docs/platform-auth").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.paths['/api/oauth-clients/list']").exists()
                .jsonPath("$.paths['/api/jwks/generate']").exists()
                .jsonPath("$.paths['/auth/session/keepalive']").exists()
                .jsonPath("$.paths['/internal/private']").doesNotExist();
        assertThat(AUTH.take().uri()).isEqualTo("/auth/v3/api-docs");
    }

    @Test
    void openingDocsDoesNotExposeOtherServicesOrBusinessMethods() {
        client.get().uri("/v3/api-docs/k8s-server").exchange().expectStatus().isUnauthorized();
        client.post().uri("/v3/api-docs/platform-auth").exchange().expectStatus().isUnauthorized();
        client.post().uri("/api/oauth-clients/list").exchange().expectStatus().isUnauthorized();
    }
}
