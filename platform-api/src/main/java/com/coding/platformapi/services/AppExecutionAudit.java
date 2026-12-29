package com.coding.platformapi.services;

import com.coding.common.audit.*;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.system.PlatformAuditLogMapper;
import com.coding.data.models.system.*;
import java.util.Date;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 记录应用执行过程的审计信息。 */
@Component
@Slf4j
@RequiredArgsConstructor
public class AppExecutionAudit {
    private final PlatformAuditLogMapper logs;
    private final AuditRecorder recorder;

    /** 将执行身份和应用操作结果写入审计信息。 */
    void record(PlatformAppExecution execution, String action) {
        try {
            PlatformAuditLog row = new PlatformAuditLog();
            AuditTrail.apply(row);
            row.setExecutionId(execution.getId().toString());
            row.setOccurredAt(new Date());
            row.setAction(action);
            row.setTargetName(execution.getAppId());
            row.setActorUsername(execution.getStartedBy() == null ? AuditRecorder.UNKNOWN_ACTOR : execution.getStartedBy());
            // 优先沿用最近一次提交时的操作者和访问视图。找不到提交记录时保留执行记录中的发起人。
            PlatformAuditLog submission = logs.latestSubmission(row.getExecutionId());
            if (submission != null) {
                row.setActorUsername(submission.getActorUsername());
                row.setActorDisplayName(submission.getActorDisplayName());
                row.setViewType(submission.getViewType());
                row.setAccessMode(submission.getAccessMode());
                row.setTenantId(submission.getTenantId());
                row.setClusterId(submission.getClusterId());
                row.setNamespace(submission.getNamespace());
            }
            boolean failed = "FAILED".equals(execution.getStatus()) || "INTERRUPTED".equals(execution.getStatus());
            row.setResult(failed ? "FAILED" : "SUCCESS");
            if (failed) {
                row.setErrorCode(execution.getStatus());
                row.setErrorMsg("INTERRUPTED".equals(execution.getStatus()) ? "授权或凭据失效，执行中断" : "发布失败，请查看执行记录");
            }
            recorder.record(row);
        } catch (Exception error) {
            log.warn("记录发布审计失败 execution={}", execution.getId(), FailureDiagnostics.diagnostic(error));
        }
    }
}
