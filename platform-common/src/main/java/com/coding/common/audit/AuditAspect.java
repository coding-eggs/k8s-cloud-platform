package com.coding.common.audit;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.common.security.AuthContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Date;

/**
 * 写操作的审计切面：包住带 {@link Auditable} 的 **Controller** 方法。
 *
 * <h3>为什么切 Controller 而不是 Service</h3>
 * 审计的单元是「**一次用户请求**」，不是「一次内部方法调用」——拦截点就该是定义这条边界的层：
 * <ul>
 *   <li><b>粒度天然正确</b>：端点与用户动作 1:1；Service 方法可能被多个入口复用、或被内部编排调用
 *       （例如 {@code TenantService.create} 内部调 {@code TenantMemberService.add}，
 *       标在 Service 上会让一次「创建租户」记两条）。</li>
 *   <li><b>与 403 记录同层同粒度</b>：那条已在 HTTP 边界（{@code accessDeniedHandler}），
 *       整条审计轨统一在「请求边界」，心智模型一致。</li>
 *   <li><b>覆盖面可枚举</b>：写端点集合就在权限表里；标在 Service 上这份清单根本不存在。</li>
 *   <li>直接拿得到 URL / 来源 IP / User-Agent，写操作记录也能带 {@code requestPath}。</li>
 * </ul>
 *
 * <p><b>不需要 {@code @Order}</b>：Controller 不带 {@code @Transactional}，而它调用的 Service 事务
 * 都在方法内部完成 —— 切面记录时所有内层事务都已提交或回滚，看到的是真实结果。
 * （若将来有人给 controller 加 {@code @Transactional}，这里就要重新考虑顺序。）
 *
 * <h3>结果语义</h3>
 * 方法正常返回记 {@code SUCCESS}，抛异常记 {@code FAILED} 并原样抛回。
 * 普通审计异常只记脱敏日志。审计 Error 在业务正常返回时继续传播，双重失败时保留原业务异常。
 *
 * <p><b>已知限制</b>：审计记的是「这次请求的成败」，**不等于内部所有改动都回滚了** ——
 * 复合操作里各 Service 方法有各自独立的事务，第 2 个失败时第 1 个可能已提交。
 *
 * <h3>为什么用 @Around 而不是 @AfterThrowing</h3>
 * 成功与失败必须是**同一条记录**里的不同 result，而不是两条互不相干的记录 ——
 * 否则「重试 / 重发」会在表里留下两条，读的人分不清。
 */
@Slf4j
@Aspect
@RequiredArgsConstructor
public class AuditAspect {

    private final AuditRecorder auditRecorder;

    private final AuthContext authContext;

    private final AuditTargetResolver targetResolver;

    /**
     * 在请求的审计上下文内执行一次业务调用并记录结果。
     *
     * @param pjp 被审计的 Controller 调用
     * @param auditable 方法上声明的审计动作和目标
     * @return 业务方法的原始返回值
     * @throws Throwable 业务方法的原始异常，或业务正常返回后审计阶段的 Error
     */
    @Around("@annotation(auditable)")
    public Object around(ProceedingJoinPoint pjp, Auditable auditable) throws Throwable {
        long start = System.currentTimeMillis();
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        String requestId = attrs instanceof ServletRequestAttributes servlet ?
                servlet.getRequest().getHeader(AuditHeaders.REQUEST) : null;
        try (AuditTrail ignored = AuditTrail.open(requestId, null)) {
            Object result;
            try {
                result = pjp.proceed();
            } catch (Throwable businessFailure) {
                // proceed 允许抛出任意 Throwable。记录失败后原样抛回，保留业务异常的类型和实例。
                recordOutcome(pjp, auditable, businessFailure, start);
                throw businessFailure;
            }
            // 成功审计放在业务捕获范围外，审计自己的 Error 不应触发第二次失败审计。
            recordOutcome(pjp, auditable, null, start);
            return result;
        }
    }

    /** 普通审计故障不改变业务结果。仅在业务已经失败时阻止审计 Error 覆盖原异常。 */
    private void recordOutcome(ProceedingJoinPoint pjp, Auditable auditable, Throwable businessFailure, long start) {
        AuditResult result = businessFailure == null ? AuditResult.SUCCESS : AuditResult.FAILED;
        String action = null;
        try {
            // 动作只读取一次，注解解析失败时日志不能再次触发同一异常。
            action = auditable.action();
            auditRecorder.record(build(pjp, auditable, action, result, businessFailure, start));
        } catch (Exception auditFailure) {
            logFailure(action, result, auditFailure);
        } catch (Error auditError) {
            if (businessFailure == null) {
                throw auditError;
            }
            // 不把原始审计错误附加到业务异常，避免上层打印异常链时带出 SQL 或请求内容。
            logFailure(action, result, auditError);
        }
    }

    private static void logFailure(String action, AuditResult result, Throwable failure) {
        log.error("审计记录失败 action={} result={} requestId={} type={}",
                AuditRecorder.actionForLog(action), result, AuditTrail.requestId(), failure.getClass().getName());
    }

    /** 汇总请求、身份、操作目标及执行结果，构建审计记录。 */
    private PlatformAuditLog build(ProceedingJoinPoint pjp, Auditable auditable, String action,
                                   AuditResult result, Throwable error, long start) {
        PlatformAuditLog r = new PlatformAuditLog();
        r.setOccurredAt(new Date());
        r.setAction(action);
        r.setResult(result.name());
        r.setDurationMs((int) (System.currentTimeMillis() - start));

        TokenUserInfo user = authContext.current();
        r.setActorUsername(user != null && StringUtils.hasText(user.getUsername())
                ? user.getUsername() : sessionUsername());
        r.setActorDisplayName(user == null ? null : user.getDisplayName());

        // 取出并移除本次请求中业务层已解析的审计目标。
        AuditTargetResolver.ResolvedTarget resolvedTarget = targetResolver.takeResolvedTarget();
        // 业务层未提供目标时才按审计注解或方法参数解析名称。
        r.setTargetName(resolvedTarget != null ? resolvedTarget.name()
                : targetResolver.resolveTarget(pjp, auditable.target()));

        // 名称和作用域使用同一来源，避免把已解析的目标与请求中的范围混用。
        AuditTargetResolver.Scope scope = resolvedTarget != null ? resolvedTarget.scope()
                : targetResolver.resolveScope(pjp, auditable.scope());
        // 代管租户取自认证上下文，优先于业务目标所属的租户。
        String hat = authContext.hatTenantId();
        // 请求参数中的租户不能作为已核实的代管身份。
        r.setTenantId(hat != null ? hat : resolvedTarget != null ? scope.tenantId() : null);
        r.setClusterId(scope.clusterId());
        r.setNamespace(scope.namespace());

        AuditTrail.apply(r);
        AuditTrail.mode(r, SecurityContextHolder.getContext().getAuthentication(), hat);
        if (error instanceof CloudPlatformException cpe) {
            r.setErrorCode(String.valueOf(cpe.getCode()));
            // 创建账号也会下发初始口令，动作名本身不包含 password。
            boolean sensitive = AuditAction.MIDDLEWARE_USER_CREATE.equals(action)
                    || action.matches("(?i).*(secret|credential|token|password|exec|cert).*");
            r.setErrorMsg(sensitive ? "敏感操作失败" : truncate(cpe.getMsg(), 512));
        } else if (error != null) {
            r.setErrorMsg(error.getClass().getSimpleName());
        }

        // 切在本层，请求上下文照例存在；但非 HTTP 线程（将来的定时任务）取不到时留空，绝不抛（spec §5.2）
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            r.setClientIp(sra.getRequest().getRemoteAddr());
            r.setUserAgent(sra.getRequest().getHeader("User-Agent"));
            // 经网关时记外部路径（与网关写的 DENIED 同口径）；直连（本地开发）退回实收路径
            String original = sra.getRequest().getHeader(AuditHeaders.ORIGINAL_PATH);
            r.setRequestPath(StringUtils.hasText(original) ? original : sra.getRequest().getRequestURI());
            r.setHttpMethod(sra.getRequest().getMethod());
        }
        return r;
    }

    /**
     * 不是 JWT 身份时的兜底：auth 的自助接口（改密码 / 改资料）走登录会话，principal 是 UserDetails。
     * 匿名 / 未登录 → unknown。
     */
    private static String sessionUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken
                || !StringUtils.hasText(auth.getName())) {
            return AuditRecorder.UNKNOWN_ACTOR;
        }
        return auth.getName();
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
