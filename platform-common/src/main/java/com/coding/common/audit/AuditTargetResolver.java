package com.coding.common.audit;

import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.lang.reflect.Method;

/**
 * 从被切的 Service 方法上抽出「目标对象名」与「上下文」。
 *
 * <p><b>显式优先、隐式兜底</b>：注解给了 SpEL 就用 SpEL；没给就按命名约定探测 ——
 * 方法参数名，或**单个 DTO 参数的一级字段名**（{@code name} / {@code tenantId} /
 * {@code clusterId} / {@code namespace}）。这正是本平台 DTO 的统一形状，所以简单场景零配置。
 *
 * <p><b>探测深度只到一级，不递归</b>：嵌套结构（如 {@code #req.spec.foo}）必须走显式 SpEL ——
 * 规则简单可预测比「猜得深」更重要（spec §3.2）。
 *
 * <p><b>求值失败不致命</b>：任何异常都降级为 null + 一条 warn，绝不让业务方法因注解写错而挂（spec §3.3）。
 * fail-open 同样适用于 SpEL。
 */
@Slf4j
public class AuditTargetResolver {

    private static final ParameterNameDiscoverer NAME_DISCOVERER = new DefaultParameterNameDiscoverer();

    private static final String FIELD_NAME = "name";

    private static final String FIELD_TENANT_ID = "tenantId";

    private static final String FIELD_CLUSTER_ID = "clusterId";

    private static final String FIELD_NAMESPACE = "namespace";
    private static final String RESOLVED_TARGET_ATTRIBUTE = AuditTargetResolver.class.getName() + ".resolvedTarget";

    private final SpelExpressionParser parser = new SpelExpressionParser();

    /**
     * 审计上下文三元组；任一取不到即为 null。
     *
     * @param tenantId 租户标识
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     */
    public record Scope(String tenantId, String clusterId, String namespace) {
    }

    /**
     * 从审计调用参数解析出的操作目标。
     *
     * @param name 审计目标名称
     * @param scope 目标所属作用域
     */
    record ResolvedTarget(String name, Scope scope) {
    }

    /** 业务层完成权限校验后，可用实际目标覆盖客户端参数中的审计归属。 */
    public static void setResolvedTarget(String name, Scope scope) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.setAttribute(RESOLVED_TARGET_ATTRIBUTE, new ResolvedTarget(name, scope), RequestAttributes.SCOPE_REQUEST);
        }
    }

    ResolvedTarget takeResolvedTarget() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs == null || !(attrs.getAttribute(RESOLVED_TARGET_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST)
                instanceof ResolvedTarget target)) {
            return null;
        }
        attrs.removeAttribute(RESOLVED_TARGET_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        return target;
    }

    /**
     * 目标对象名：SpEL 优先，否则探测名为 {@code name} 的参数 / DTO 一级字段。
     */
    public String resolveTarget(ProceedingJoinPoint pjp, String spel) {
        if (StringUtils.hasText(spel)) {
            // 显式配置了表达式时直接使用求值结果，即使为空也不再按参数名探测。
            return asString(evaluate(pjp, spel));
        }
        return probe(pjp, FIELD_NAME);
    }

    /**
     * 上下文三元组：SpEL 优先（按 tenantId, clusterId, namespace 顺序取逗号分隔的表达式），
     * 否则各自按名探测。
     */
    public Scope resolveScope(ProceedingJoinPoint pjp, String spel) {
        if (StringUtils.hasText(spel)) {
            String[] parts = spel.split(",");
            // 表达式按租户、集群、命名空间依次求值，未提供的位置留空。
            return new Scope(
                    parts.length > 0 ? asString(evaluate(pjp, parts[0].trim())) : null,
                    parts.length > 1 ? asString(evaluate(pjp, parts[1].trim())) : null,
                    parts.length > 2 ? asString(evaluate(pjp, parts[2].trim())) : null);
        }
        return new Scope(probe(pjp, FIELD_TENANT_ID), probe(pjp, FIELD_CLUSTER_ID), probe(pjp, FIELD_NAMESPACE));
    }

    // ------------------------------------------------------------------ 内部

    private Object evaluate(ProceedingJoinPoint pjp, String spel) {
        try {
            Expression expression = parser.parseExpression(spel);
            StandardEvaluationContext ctx = new StandardEvaluationContext();
            String[] paramNames = paramNames(pjp);
            Object[] args = pjp.getArgs();
            for (int i = 0; i < args.length; i++) {
                String pname = paramNames != null && i < paramNames.length ? paramNames[i] : "arg" + i;
                ctx.setVariable(pname, args[i]);
            }
            return expression.getValue(ctx);
        } catch (Exception e) {
            // 表达式求值失败时保留原有空值降级，不输出可能携带实际参数的表达式和异常原文。
            log.warn("审计注解 SpEL 求值失败，字段降级为 null requestId={} type={}",
                    AuditTrail.requestId(), e.getClass().getName());
            return null;
        }
    }

    /**
     * 按名探测：先看与方法参数同名的字符串参数，再看单个 DTO 参数的一级字段。
     */
    private String probe(ProceedingJoinPoint pjp, String field) {
        try {
            String[] paramNames = paramNames(pjp);
            Object[] args = pjp.getArgs();
            // 依次探测到首个非 null 值即停止，空字符串也算命中。
            String value = null;
            for (int i = 0; i < args.length && value == null; i++) {
                value = probeArgument(args[i], paramNames, i, field);
            }
            return value;
        } catch (Exception e) {
            log.warn("审计上下文探测失败，字段降级为 null field={} requestId={} type={}",
                    field, AuditTrail.requestId(), e.getClass().getName());
        }
        return null;
    }

    /** 无参数名时跳过字符串，仍可从后续平台对象中读取同名属性。 */
    private String probeArgument(Object arg, String[] paramNames, int index, String field) {
        if (arg == null) {
            return null;
        }
        if (arg instanceof String value) {
            String name = paramNames != null && index < paramNames.length ? paramNames[index] : null;
            return field.equals(name) ? value : null;
        }
        return isPlainPojo(arg) ? readGetter(arg, field) : null;
    }

    private String[] paramNames(ProceedingJoinPoint pjp) {
        MethodSignature sig = (MethodSignature) pjp.getSignature();
        Method method = sig.getMethod();
        return NAME_DISCOVERER.getParameterNames(method);
    }

    /** 只对平台自己的类做反射读字段，跳过 JDK / Spring 类型（避免在无关对象上乱找 getter）。 */
    private boolean isPlainPojo(Object o) {
        return o.getClass().getName().startsWith("com.coding.");
    }

    private String readGetter(Object target, String field) {
        String getter = "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        try {
            Object v = target.getClass().getMethod(getter).invoke(target);
            return v == null ? null : String.valueOf(v);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private String asString(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
