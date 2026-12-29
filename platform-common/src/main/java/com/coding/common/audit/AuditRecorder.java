package com.coding.common.audit;

import com.coding.data.models.system.PlatformAuditLog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 审计记录的写入门面（servlet 业务服务共用）：**fail-open 包装**。
 *
 * <p>实际写库经 {@link AuditWriter}（独立事务）—— 本类**不直接调 mapper.insert**，
 * 否则 REQUIRES_NEW 会因为同类自调用而失效（见 AuditWriter 的类注释）。
 *
 * <p>网关产生的 403 由 {@code GatewayDeniedAuditor} 单独写入。Pod 终端建连时的拒绝事件可通过本类记录。
 */
@Slf4j
@RequiredArgsConstructor
public class AuditRecorder {

    /** 身份取不到时记的字面量（不记 NULL —— 与「平台侧无租户操作」的 NULL 语义区分开） */
    public static final String UNKNOWN_ACTOR = "unknown";

    // 对齐审计表的动作码长度，兼容控制器直接声明的多段动作，如 node:expansion:create。
    private static final int MAX_ACTION_LENGTH = 64;
    private static final Pattern ACTION = Pattern.compile("[a-z][a-z0-9_-]*(?::[a-z][a-z0-9_-]*)+");
    private static final Set<String> RESULTS = Set.of(AuditResult.SUCCESS.name(), AuditResult.FAILED.name(),
            AuditResult.DENIED.name());
    private static final Pattern REQUEST_ID = Pattern.compile(
            "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private final AuditWriter writer;

    /**
     * 通过独立事务写入审计，普通写入异常只记脱敏日志，Error 由调用方处理。
     *
     * @param record 本次操作的审计记录
     */
    public void record(PlatformAuditLog record) {
        try {
            writer.write(record);
        } catch (Exception e) {
            // 数据库异常可能包含完整 SQL。后台任务也直接调用这里，日志只接受规定格式的关联字段。
            String result = record.getResult();
            String requestId = record.getRequestId();
            log.error("审计写入失败 action={} result={} requestId={} type={}",
                    actionForLog(record.getAction()), result != null && RESULTS.contains(result) ? result : null,
                    requestId != null && REQUEST_ID.matcher(requestId).matches() ? requestId : null,
                    e.getClass().getName());
        }
    }

    /** 非标准动作不进入诊断日志，写库仍使用原始记录。 */
    static String actionForLog(String action) {
        return action != null && action.length() <= MAX_ACTION_LENGTH && ACTION.matcher(action).matches()
                ? action : null;
    }
}
