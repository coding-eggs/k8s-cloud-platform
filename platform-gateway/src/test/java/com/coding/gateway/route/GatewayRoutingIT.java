package com.coding.gateway.route;

import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.gateway.support.PermitAllSecurity;
import com.coding.gateway.support.UpstreamStub;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证网关外部路径到上游服务内部路径的改写。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PermitAllSecurity.class)
class GatewayRoutingIT {

    static final UpstreamStub API = new UpstreamStub();
    static final UpstreamStub AUTH = new UpstreamStub();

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

    @MockitoBean
    PlatformPermissionMapper permissionMapper;

    @LocalServerPort
    int port;

    WebTestClient client;

    @BeforeEach
    void client() {
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }

    @Test
    void authClientRouteRewritesToInternalPathKeepingQueryAndAuthorization() throws Exception {
        client.post().uri("/api/oauth-clients/list?x=1").header("Authorization", "Bearer t0k")
                .exchange().expectStatus().isOk();

        UpstreamStub.Received r = AUTH.take();
        assertThat(r.method()).isEqualTo("POST");
        assertThat(r.uri()).isEqualTo("/auth/internal/clients/list?x=1");
        assertThat(r.authorization()).isEqualTo("Bearer t0k");
    }

    @Test
    void apiRouteKeepsPathAndAccessTokenQuery() throws Exception {
        client.get().uri("/api/pods/a/logs?access_token=abc&tenantId=t1").exchange().expectStatus().isOk();

        assertThat(API.take().uri()).isEqualTo("/api/pods/a/logs?access_token=abc&tenantId=t1");
    }

    /** 上游审计记外部路径（与网关 DENIED 同口径）：网关转发时附原始路径，不含 query */
    @Test
    void forwardsOriginalExternalPathForAudit() throws Exception {
        client.post().uri("/api/oauth-clients/create?x=1").exchange().expectStatus().isOk();

        UpstreamStub.Received r = AUTH.take();
        assertThat(r.uri()).isEqualTo("/auth/internal/clients/create?x=1");
        assertThat(r.originalPath()).isEqualTo("/api/oauth-clients/create");
    }

    /** 客户端自带的同名头不能透传：一律以网关算的为准 */
    @Test
    void clientSuppliedOriginalPathIsOverwritten() throws Exception {
        client.get().uri("/api/pods/a/logs").header("X-Platform-Original-Path", "/evil").exchange().expectStatus().isOk();

        assertThat(API.take().originalPath()).isEqualTo("/api/pods/a/logs");
    }

    /** 不带斜杠的 /api/oauth-clients 不属于 auth 路由（与鉴权解析一致）：落到 api，路径原样 */
    @Test
    void barePrefixWithoutTrailingSlashGoesToApi() throws Exception {
        client.post().uri("/api/oauth-clients").exchange().expectStatus().isOk();

        assertThat(API.take().uri()).isEqualTo("/api/oauth-clients");
        assertThat(AUTH.nothingReceived()).isTrue();
    }
}
