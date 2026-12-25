package com.coding.common.audit;

import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.data.models.system.PlatformAuditLog;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.springframework.security.core.Authentication;

/** 仅在当前请求或任务内收集执行证据，不参与授权。 */
public final class AuditTrail implements AutoCloseable {
    private static final ThreadLocal<AuditTrail> CURRENT = new ThreadLocal<>();
    private final AuditTrail previous;
    private final BiConsumer<String,String> publish;
    private final String request;
    private String tenant, cluster, namespace, identity, execution;

    private AuditTrail(String request, BiConsumer<String,String> publish) {
        this.previous = CURRENT.get();
        this.request = validId(request);
        this.publish = publish;
        CURRENT.set(this);
    }

    /** 建立本次操作的审计上下文。 */
    public static AuditTrail open(String request, BiConsumer<String,String> publish) {
        return new AuditTrail(request, publish);
    }

    /** 判断标识能否用于审计关联。 */
    public static String validId(String id) {
        if (id != null && id.length() == 36) {
            // 无法解析为 UUID 的输入与缺失标识一样，都会重新生成审计标识。
            try { return UUID.fromString(id).toString(); } catch (IllegalArgumentException ignored) { }
        }
        return UUID.randomUUID().toString();
    }

    /** 读取审计关联的请求标识。 */
    public static String requestId() { return CURRENT.get() == null ? null : CURRENT.get().request; }
    /** 读取关联的执行标识。 */
    public static String executionId() { return CURRENT.get() == null ? null : CURRENT.get().execution; }

    /** 记录执行关联信息。 */
    public static void execution(Long id) {
        AuditTrail s = CURRENT.get();
        if (s != null && id != null) {
            s.execution = id.toString();
        }
    }

    /** 记录核验阶段的审计信息。 */
    public static <T> T verifying(Supplier<T> check) {
        AuditTrail s = CURRENT.get();
        if (s == null) {
            return check.get();
        }
        CURRENT.remove();
        // 临时切换的审计上下文只对本次调用生效，结束后恢复原值。
        try { return check.get(); } finally { CURRENT.set(s); }
    }

    /** 记录本次操作的目标。 */
    public static void target(String tenant, String cluster, String ns) {
        AuditTrail s = CURRENT.get();
        if (s == null || cluster == null || ns == null || s.cluster != null) {
            return;
        }
        s.tenant = tenant;
        s.cluster = cluster;
        s.namespace = ns;
        if (s.publish != null) {
            s.publish.accept(AuditHeaders.TARGET, (tenant == null ? "" : tenant) + "/" + cluster + "/" + ns);
        }
    }

    /** 接收审计目标信息。 */
    public static void acceptTarget(String target) {
        if (target == null) {
            return;
        }
        String[] parts = target.split("/", -1);
        if (parts.length == 3 && !parts[1].isBlank() && !parts[2].isBlank()) {
            target(parts[0].isEmpty() ? null : parts[0],parts[1],parts[2]);
        }
    }

    /** 补充审计身份信息。 */
    public static void identity(String value) {
        AuditTrail s = CURRENT.get();
        if (s == null || value == null || !value.matches("ADMIN|MULTIPLE|SA:[a-z0-9.-]{1,63}")) {
            return;
        }
        s.identity = s.identity == null || value.equals(s.identity) ? value : "MULTIPLE";
        if (s.publish != null) {
            s.publish.accept(AuditHeaders.IDENTITY, s.identity);
        }
    }

    /** 确定审计记录中的操作模式。 */
    public static void mode(PlatformAuditLog row, Authentication auth, String hat) {
        if (hat != null) {
            row.setViewType("TENANT");
            boolean delegated = auth != null && auth.getAuthorities().stream()
                    .anyMatch(a -> PlatformJwtAuthenticationConverter.DELEGATED_VIEW.equals(a.getAuthority()));
            row.setAccessMode(delegated ? "TENANT_DELEGATED" : "TENANT_MEMBER");
        } else if (auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY.equals(a.getAuthority()))) {
            row.setViewType("PLATFORM");
            row.setAccessMode(row.getTenantId() == null ? "PLATFORM" : "PLATFORM_DELEGATED");
        }
    }

    /** 将已收集的上下文应用到审计记录。 */
    public static void apply(PlatformAuditLog row) {
        AuditTrail s = CURRENT.get();
        if (s == null) {
            return;
        }
        row.setRequestId(s.request);
        row.setExecutionId(s.execution);
        row.setExecutionIdentity(s.identity == null ? "NONE" : s.identity);
        if (s.cluster != null) {
            row.setTenantId(s.tenant);
            row.setClusterId(s.cluster);
            row.setNamespace(s.namespace);
        }
    }

    /** 结束当前审计上下文。 */
    @Override public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
