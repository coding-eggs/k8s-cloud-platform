package com.coding.common.audit;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.data.models.system.UserTenantInfo;
import com.coding.common.security.AuthContext;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link AuditAspect}：成功 / 失败的字段与结果、异常原样抛回、信息不全时仍落记录。
 *
 * <p>切面切的是 **Controller** 方法，所以下面那些「被切的方法」按 controller 的真实签名造
 * （路径参数 + DTO 混合），用来钉住 SpEL 与按名探测在那一层照样成立。
 *
 * <p>用**真实**的 {@link AuditTargetResolver}（它是纯函数、无 Spring 依赖），
 * 只把 {@link AuditRecorder} 与 {@link AuthContext} 换成替身 —— 这样「目标/上下文从哪来」
 * 是一条端到端断言，而不是对着 mock 断言。
 */
class AuditAspectTest {

    AuditRecorder auditRecorder = mock(AuditRecorder.class);
    AuthContext authContext = mock(AuthContext.class);
    AuditTargetResolver resolver = new AuditTargetResolver();
    AuditAspect aspect = new AuditAspect(auditRecorder, authContext, resolver);

    // ---- 被切的方法（只提供签名与参数名，不会被真正调用） ----

    @SuppressWarnings("unused")
    private void delete(String name, String tenantId, String clusterId, String namespace) {
    }

    @SuppressWarnings("unused")
    private void noTenantParam(String name, String clusterId, String namespace) {
    }

    @SuppressWarnings("unused")
    private void lonely(String name) {
    }

    private TokenUserInfo user(String username) {
        TokenUserInfo u = new TokenUserInfo();
        u.setUsername(username);
        u.setDisplayName("显示名");
        UserTenantInfo ti = new UserTenantInfo();
        ti.setTenantId("t-hat");
        u.setTenantInfo(ti);
        return u;
    }

    private ProceedingJoinPoint pjp(String method, Class<?>[] types, Object[] args,
                                    Object result, Throwable toThrow) throws Throwable {
        Method m = AuditAspectTest.class.getDeclaredMethod(method, types);
        MethodSignature sig = mock(MethodSignature.class);
        when(sig.getMethod()).thenReturn(m);
        when(sig.getName()).thenReturn(method);
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.getSignature()).thenReturn(sig);
        when(pjp.getArgs()).thenReturn(args);
        if (toThrow != null) {
            when(pjp.proceed()).thenThrow(toThrow);
        } else {
            when(pjp.proceed()).thenReturn(result);
        }
        return pjp;
    }

    /** 走 delete(String,String,String,String) 的 join point */
    private ProceedingJoinPoint deletePjp(Object result, Throwable toThrow) throws Throwable {
        return pjp("delete",
                new Class<?>[]{String.class, String.class, String.class, String.class},
                new Object[]{"web-a", "t1", "c1", "ns1"}, result, toThrow);
    }

    private Auditable ann(String target) {
        return new Auditable() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return Auditable.class;
            }

            @Override
            public String action() {
                return AuditAction.WORKLOAD_DELETE;
            }

            @Override
            public String target() {
                return target;
            }

            @Override
            public String scope() {
                return "";
            }
        };
    }

    @Test
    void successRecordsWithResolvedTargetAndScope() throws Throwable {
        when(authContext.current()).thenReturn(user("alice"));

        aspect.around(deletePjp("ok", null), ann(""));

        PlatformAuditLog r = capture();
        assertThat(r.getResult()).isEqualTo(AuditResult.SUCCESS.name());
        assertThat(r.getAction()).isEqualTo(AuditAction.WORKLOAD_DELETE);
        assertThat(r.getTargetName()).isEqualTo("web-a");
        assertThat(r.getClusterId()).isEqualTo("c1");
        assertThat(r.getNamespace()).isEqualTo("ns1");
        // 参数里的 tenantId 优先于 token 帽（代操作时记的是被操作的租户，spec §5.6）
        assertThat(r.getTenantId()).isNull(); // 请求中的租户没有经过归属核实
        assertThat(r.getActorUsername()).isEqualTo("alice");
        assertThat(r.getActorDisplayName()).isEqualTo("显示名");
        assertThat(r.getErrorCode()).isNull();
        assertThat(r.getDurationMs()).isNotNull();
    }

    @Test
    void tenantIdFallsBackToTokenHatWhenParamsCarryNone() throws Throwable {
        when(authContext.current()).thenReturn(user("alice"));
        when(authContext.hatTenantId()).thenReturn("t-hat");

        aspect.around(pjp("noTenantParam",
                new Class<?>[]{String.class, String.class, String.class},
                new Object[]{"web-a", "c1", "ns1"}, "ok", null), ann(""));

        assertThat(capture().getTenantId()).isEqualTo("t-hat");
    }

    @Test
    void failedRecordsBusinessCodeAndRethrows() throws Throwable {
        when(authContext.current()).thenReturn(user("alice"));
        CloudPlatformException boom =
                new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "该命名空间仍分配给租户");

        assertThatThrownBy(() -> aspect.around(deletePjp(null, boom), ann("")))
                .isSameAs(boom);

        PlatformAuditLog r = capture();
        assertThat(r.getResult()).isEqualTo(AuditResult.FAILED.name());
        assertThat(r.getErrorCode())
                .isEqualTo(String.valueOf(EnumResponseType.BEAN_VALIDATION_EXCEPTION.getCode()));
        assertThat(r.getErrorMsg()).isEqualTo("该命名空间仍分配给租户");
    }

    @Test
    void unexpectedExceptionAlsoRecordsFailedAndRethrows() throws Throwable {
        when(authContext.current()).thenReturn(user("alice"));

        assertThatThrownBy(() -> aspect.around(deletePjp(null, new IllegalStateException("boom")), ann("")))
                .isInstanceOf(IllegalStateException.class);

        PlatformAuditLog r = capture();
        assertThat(r.getResult()).isEqualTo(AuditResult.FAILED.name());
        assertThat(r.getErrorMsg()).contains("IllegalStateException");
    }

    @Test
    void auditFailureNeverBreaksBusiness() throws Throwable {
        when(authContext.current()).thenReturn(user("alice"));
        doThrow(new RuntimeException("db down")).when(auditRecorder).record(any());

        // service.record 本身已是 fail-open；这里再钉一次 Aspect 不得因此改变业务返回
        assertThat(aspect.around(deletePjp("ok", null), ann(""))).isEqualTo("ok");
    }

    /** 敏感操作仅保存业务码和固定提示，不改变交给原调用方的异常。 */
    @ParameterizedTest
    @ValueSource(strings = {AuditAction.ACCOUNT_PASSWORD, AuditAction.MIDDLEWARE_USER_CREATE,
            AuditAction.MIDDLEWARE_USER_PASSWORD})
    void sensitiveFailureKeepsOnlyCodeAndSafeMessageInAudit(String action) throws Throwable {
        Auditable password = mock(Auditable.class);
        when(password.action()).thenReturn(action);
        CloudPlatformException business = new CloudPlatformException(EnumResponseType.ERROR, "private-password");

        assertThatThrownBy(() -> aspect.around(deletePjp(null, business), password)).isSameAs(business);

        PlatformAuditLog row = capture();
        assertThat(row.getAction()).isEqualTo(action);
        assertThat(row.getResult()).isEqualTo("FAILED");
        assertThat(row.getErrorCode()).isEqualTo(String.valueOf(business.getCode()));
        assertThat(row.getErrorMsg()).isEqualTo("敏感操作失败");
        assertThat(business.getMessage()).isEqualTo("private-password");
    }

    /** 业务抛出的 Error 也要记一次失败审计，并将同一个错误对象交还调用方。 */
    @Test
    void businessErrorIsRecordedAndRethrownUnchanged() throws Throwable {
        LinkageError business = new LinkageError("business-marker");
        ProceedingJoinPoint call = deletePjp(null, business);

        assertThatThrownBy(() -> aspect.around(call, ann(""))).isSameAs(business);

        verify(call).proceed();
        PlatformAuditLog row = capture();
        assertThat(row.getResult()).isEqualTo("FAILED");
        assertThat(row.getErrorMsg()).isEqualTo("LinkageError");
        assertThat(AuditTrail.requestId()).isNull();
    }

    /** 业务成功后，构建或写入审计时发生的 Error 必须向上传播，不能当作业务失败再记一次。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void auditErrorAfterSuccessPropagatesAndRestoresOuterTrail(boolean duringBuild) throws Throwable {
        LinkageError failure = new LinkageError("audit-marker");
        ProceedingJoinPoint call = deletePjp("ok", null);
        failAudit(duringBuild, failure);

        try (AuditTrail outer = AuditTrail.open(null, null)) {
            String prior = AuditTrail.requestId();
            assertThatThrownBy(() -> aspect.around(call, ann(""))).isSameAs(failure);
            assertThat(AuditTrail.requestId()).isEqualTo(prior);
        }
        verify(call).proceed();
        if (duringBuild) {
            verifyNoInteractions(auditRecorder);
        } else {
            assertThat(capture().getResult()).isEqualTo("SUCCESS");
        }
        assertThat(AuditTrail.requestId()).isNull();
    }

    /** 构建记录失败仍返回原结果，日志只保留受信任的请求标识、动作、结果和异常类型。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedBuildPreservesResponseAndRedactsDiagnostics(CapturedOutput output) throws Throwable {
        String requestId = "12345678-1234-1234-1234-123456789abc";
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/private-path");
        request.addHeader(AuditHeaders.REQUEST, requestId);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        Object response = new Object();
        IllegalStateException failure = new IllegalStateException("private-message",
                new IllegalArgumentException("private-cause"));
        failure.addSuppressed(new IllegalStateException("private-suppressed"));
        failAudit(true, failure);
        try {
            assertThat(aspect.around(deletePjp(response, null), ann(""))).isSameAs(response);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        verifyNoInteractions(auditRecorder);
        assertThat(AuditTrail.requestId()).isNull();
        assertThat(output.getAll()).contains(requestId, AuditAction.WORKLOAD_DELETE, "SUCCESS", "IllegalStateException")
                .doesNotContain("private-");
    }

    /** 两边都失败时保留原业务异常，避免上层打印原异常时经 suppressed 泄露审计信息。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void businessFailureWinsOverAuditError(boolean duringBuild, CapturedOutput output) throws Throwable {
        CloudPlatformException business = new CloudPlatformException(EnumResponseType.ERROR, "business-marker");
        IllegalArgumentException prior = new IllegalArgumentException("existing-marker");
        business.addSuppressed(prior);
        ProceedingJoinPoint call = deletePjp(null, business);
        failAudit(duringBuild, new LinkageError("private-audit-error"));

        assertThatThrownBy(() -> aspect.around(call, ann(""))).isSameAs(business);

        verify(call).proceed();
        assertThat(business.getSuppressed()).containsExactly(prior);
        assertThat(AuditTrail.requestId()).isNull();
        assertThat(output.getAll()).contains(AuditAction.WORKLOAD_DELETE, "FAILED", "LinkageError")
                .doesNotContain("private-audit-error", "business-marker", "existing-marker");
        if (duringBuild) {
            verifyNoInteractions(auditRecorder);
        } else {
            assertThat(capture().getResult()).isEqualTo("FAILED");
        }
    }

    /** 业务与审计都抛普通异常时，不改业务异常的类型、实例及上下文。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void ordinaryAuditFailureDoesNotReplaceBusinessException(CapturedOutput output) throws Throwable {
        IllegalArgumentException business = new IllegalArgumentException("business-marker");
        ProceedingJoinPoint call = deletePjp(null, business);
        failAudit(false, new IllegalStateException("private-audit-exception"));

        assertThatThrownBy(() -> aspect.around(call, ann(""))).isSameAs(business);

        PlatformAuditLog row = capture();
        assertThat(row.getResult()).isEqualTo("FAILED");
        assertThat(output.getAll()).contains(row.getRequestId(), AuditAction.WORKLOAD_DELETE,
                "FAILED", "IllegalStateException").doesNotContain("private-audit-exception", "business-marker");
        assertThat(AuditTrail.requestId()).isNull();
    }

    /** 动作码本身无法读取时，错误日志不能再次读取同一个失败的注解属性。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void brokenAnnotationCannotHideBusinessError(CapturedOutput output) throws Throwable {
        Auditable broken = mock(Auditable.class);
        when(broken.action()).thenThrow(new IllegalStateException("private-annotation"));
        LinkageError business = new LinkageError("business-marker");
        ProceedingJoinPoint call = deletePjp(null, business);

        assertThatThrownBy(() -> aspect.around(call, broken)).isSameAs(business);

        verify(broken).action();
        verifyNoInteractions(auditRecorder);
        assertThat(output.getAll()).contains("FAILED", "IllegalStateException")
                .doesNotContain("private-annotation", "business-marker");
        assertThat(AuditTrail.requestId()).isNull();
    }

    private void failAudit(boolean duringBuild, Throwable failure) {
        if (duringBuild) {
            when(authContext.current()).thenThrow(failure);
        } else {
            doThrow(failure).when(auditRecorder).record(any());
        }
    }

    /** auth 的自助接口（改密码 / 改资料）走登录会话，principal 不是 Jwt：退回登录名，不能记成 unknown */
    @Test
    void sessionLoginFallsBackToAuthenticationName() throws Throwable {
        when(authContext.current()).thenReturn(null);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("bob", null, AuthorityUtils.NO_AUTHORITIES));
        try {
            aspect.around(pjp("lonely", new Class<?>[]{String.class}, new Object[]{"web-a"}, null, null), ann(""));

            assertThat(capture().getActorUsername()).isEqualTo("bob");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 匿名身份不算登录名 */
    @Test
    void anonymousStaysUnknown() throws Throwable {
        when(authContext.current()).thenReturn(null);
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "k", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        try {
            aspect.around(pjp("lonely", new Class<?>[]{String.class}, new Object[]{"web-a"}, null, null), ann(""));

            assertThat(capture().getActorUsername()).isEqualTo(AuditRecorder.UNKNOWN_ACTOR);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void insufficientInfoStillProducesRecord() throws Throwable {
        // 身份与上下文全取不到（非 HTTP 线程 / 无 token）—— 仍要落一条，字段留空、不抛
        when(authContext.current()).thenReturn(null);
        when(authContext.hatTenantId()).thenReturn(null);

        aspect.around(pjp("lonely", new Class<?>[]{String.class}, new Object[]{"web-a"}, null, null), ann(""));

        PlatformAuditLog r = capture();
        assertThat(r.getActorUsername()).isEqualTo(AuditRecorder.UNKNOWN_ACTOR);
        assertThat(r.getTargetName()).isEqualTo("web-a");
        assertThat(r.getResult()).isEqualTo(AuditResult.SUCCESS.name());
        // 单测里没有 request 上下文 → RequestContextHolder 取不到，这两项为空且不抛（spec §5.2）
        assertThat(r.getClientIp()).isNull();
        assertThat(r.getUserAgent()).isNull();
    }

    @Test
    void writeRecordCarriesRequestContext() throws Throwable {
        // 切在 Controller 层 → 请求上下文照例存在，写操作记录也能带 URL / IP / UA
        when(authContext.current()).thenReturn(user("alice"));
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/workloads/web-a");
        request.setRemoteAddr("10.0.0.7");
        request.addHeader("User-Agent", "Mozilla/5.0");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            aspect.around(deletePjp("ok", null), ann(""));

            PlatformAuditLog r = capture();
            assertThat(r.getRequestPath()).isEqualTo("/workloads/web-a");
            assertThat(r.getHttpMethod()).isEqualTo("PUT");
            assertThat(r.getClientIp()).isEqualTo("10.0.0.7");
            assertThat(r.getUserAgent()).isEqualTo("Mozilla/5.0");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    /** 经网关转发时，记网关附的外部路径（auth 实收的是 /auth/internal/clients/...，与网关 DENIED 记的对不上） */
    @Test
    void requestPathPrefersGatewayOriginalPath() throws Throwable {
        when(authContext.current()).thenReturn(user("alice"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/internal/clients/create");
        request.addHeader(AuditHeaders.ORIGINAL_PATH, "/oauth-clients/create");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            aspect.around(deletePjp("ok", null), ann(""));

            assertThat(capture().getRequestPath()).isEqualTo("/oauth-clients/create");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private PlatformAuditLog capture() {
        ArgumentCaptor<PlatformAuditLog> captor = ArgumentCaptor.forClass(PlatformAuditLog.class);
        verify(auditRecorder).record(captor.capture());
        return captor.getValue();
    }
}
