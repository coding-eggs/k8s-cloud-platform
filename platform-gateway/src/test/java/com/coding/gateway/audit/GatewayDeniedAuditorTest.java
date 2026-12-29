package com.coding.gateway.audit;

import com.coding.data.mapper.system.PlatformAuditLogMapper;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.gateway.security.GatewayAuthorizationManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证拒绝请求的审计记录是否包含身份、权限码和路径。 */
class GatewayDeniedAuditorTest {

    private final PlatformAuditLogMapper mapper = mock(PlatformAuditLogMapper.class);
    private final GatewayDeniedAuditor auditor = new GatewayDeniedAuditor(mapper, "data");

    private static JwtAuthenticationToken alice() {
        Jwt jwt = Jwt.withTokenValue("xyz").header("alg", "RS256").subject("alice")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
                .claim("data", Map.of("username", "alice", "displayName", "Alice",
                        "tenantInfo", Map.of("tenantId", "t1")))
                .build();
        return new JwtAuthenticationToken(jwt, List.of());
    }

    private PlatformAuditLog recorded() {
        ArgumentCaptor<PlatformAuditLog> c = ArgumentCaptor.forClass(PlatformAuditLog.class);
        verify(mapper).insert(c.capture());
        return c.getValue();
    }

    @Test
    void deniedRecordCarriesIdentityCodesAndPathWithoutQuery() {
        MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest
                .get("/api/ws/pod/exec?access_token=xyz")
                .header("X-Forwarded-For", "10.0.0.9, 10.0.0.1")
                .header("User-Agent", "ua"));
        ex.getAttributes().put(GatewayAuthorizationManager.DENIED_CODES_ATTR,
                new LinkedHashSet<>(List.of("platform:oauth-client:manage")));

        StepVerifier.create(auditor.record(ex, alice())).verifyComplete();

        PlatformAuditLog r = recorded();
        assertThat(r.getResult()).isEqualTo("DENIED");
        // 与 api 原 AuditDenied.mark 同格式（逗号拼接、无方括号）：审计页按 action = 权限码 精确筛选
        assertThat(r.getAction()).isEqualTo("platform:oauth-client:manage");
        assertThat(r.getRequestPath()).isEqualTo("/api/ws/pod/exec");
        assertThat(r.getHttpMethod()).isEqualTo("GET");
        assertThat(r.getActorUsername()).isEqualTo("alice");
        assertThat(r.getActorDisplayName()).isEqualTo("Alice");
        assertThat(r.getTenantId()).isEqualTo("t1");
        assertThat(r.getClientIp()).isEqualTo("10.0.0.9");
        assertThat(r.getUserAgent()).isEqualTo("ua");
        assertThat(r.getOccurredAt()).isNotNull();
        assertThat(r.toString()).doesNotContain("xyz");
    }

    @Test
    void realIpHeaderWinsOverForwardedFor() {
        MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.post("/x")
                .header("X-Real-IP", "1.2.3.4").header("X-Forwarded-For", "5.6.7.8"));

        StepVerifier.create(auditor.record(ex, alice())).verifyComplete();

        assertThat(recorded().getClientIp()).isEqualTo("1.2.3.4");
    }

    @Test
    void multipleCodesJoinedWithComma() {
        MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.post("/x"));
        ex.getAttributes().put(GatewayAuthorizationManager.DENIED_CODES_ATTR,
                new LinkedHashSet<>(List.of("a:b:view", "c:d:view")));

        StepVerifier.create(auditor.record(ex, alice())).verifyComplete();

        assertThat(recorded().getAction()).isEqualTo("a:b:view,c:d:view");
    }

    /** 与 api 现状一致：没命中权限行的拒绝也记一条，action 为空 */
    @Test
    void denialWithoutCodesStillRecordedWithNullAction() {
        StepVerifier.create(auditor.record(MockServerWebExchange.from(MockServerHttpRequest.post("/nobody")), alice()))
                .verifyComplete();

        assertThat(recorded().getAction()).isNull();
    }

    @Test
    void writeFailureNeverPropagates() {
        when(mapper.insert(any())).thenThrow(new RuntimeException("db down"));

        StepVerifier.create(auditor.record(MockServerWebExchange.from(MockServerHttpRequest.post("/x")), alice()))
                .verifyComplete();
    }

    /** 拒绝审计写入失败时仍完成请求，不把 URI、驱动参数或附带异常输出到日志。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedAuditWritePreservesDenialAndHidesParameters(CapturedOutput output) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/r12-private-path?key=r12-private-query"));
        RuntimeException failure = new IllegalStateException("r12-private-sql");
        failure.addSuppressed(new IllegalStateException("r12-private-suppressed"));
        when(mapper.insert(any(PlatformAuditLog.class))).thenThrow(failure);
        StepVerifier.create(auditor.record(exchange, alice())).verifyComplete();
        assertThat(recorded().getResult()).isEqualTo("DENIED");
        assertThat(output.getAll()).contains("审计", "IllegalStateException").doesNotContain("r12-private");
    }
}
