package com.coding.common.audit;

import com.coding.data.models.system.PlatformAuditLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 验证普通写入异常降级、错误传播、日志脱敏及写入方法的事务注解。 */
class AuditRecorderTest {

    AuditWriter writer = mock(AuditWriter.class);
    AuditRecorder svc = new AuditRecorder(writer);

    @Test
    void recordIsFailOpenWhenWriterThrows() {
        PlatformAuditLog record = new PlatformAuditLog();
        doThrow(new RuntimeException("db down")).when(writer).write(any());

        // 普通写库异常不能改变业务结果。
        assertThatCode(() -> svc.record(record)).doesNotThrowAnyException();
    }

    /** 兼顾常量和控制器直接声明的动作码，日志不得携带路径、错误正文和异常链。 */
    @ParameterizedTest
    @ValueSource(strings = {AuditAction.ACCOUNT_PASSWORD, "alert:handle", "node:expansion:create"})
    @ExtendWith(OutputCaptureExtension.class)
    void failedWriteLogsOnlyDiagnosticFields(String action, CapturedOutput output) {
        PlatformAuditLog row = new PlatformAuditLog();
        row.setRequestId("12345678-1234-1234-1234-123456789abc");
        row.setAction(action);
        row.setResult(AuditResult.FAILED.name());
        row.setRequestPath("/private-path");
        row.setErrorMsg("private-business-error");
        IllegalStateException failure = new IllegalStateException("private-sql",
                new IllegalArgumentException("private-cause"));
        failure.addSuppressed(new IllegalArgumentException("private-suppressed"));
        doThrow(failure).when(writer).write(row);

        svc.record(row);

        verify(writer).write(row);
        assertThat(output.getAll()).containsOnlyOnce("审计写入失败")
                .contains(row.getRequestId(), row.getAction(), row.getResult(), "IllegalStateException")
                .doesNotContain("private-");
    }

    /** 直接写审计的后台任务也不能通过非标准字段把任意文本带入日志。 */
    @ParameterizedTest
    @ValueSource(strings = {"private-action\nforged-line", "private-action:value?token=marker",
            "private-action:this-is-a-syntactically-valid-action-that-exceeds-the-column-limit"})
    @ExtendWith(OutputCaptureExtension.class)
    void malformedMetadataIsNotPrinted(String action, CapturedOutput output) {
        PlatformAuditLog row = new PlatformAuditLog();
        row.setRequestId("private-request-id");
        row.setAction(action);
        row.setResult("private-result");
        doThrow(new IllegalStateException("private-sql")).when(writer).write(row);

        svc.record(row);

        assertThat(output.getAll()).contains("审计写入失败", "IllegalStateException")
                .doesNotContain("private-", "forged-line");
    }

    /** 独立的审计写入只对普通异常降级，Error 由上层结合业务执行结果处理。 */
    @Test
    void writerErrorReachesTheCaller() {
        LinkageError failure = new LinkageError("writer-marker");
        PlatformAuditLog row = new PlatformAuditLog();
        doThrow(failure).when(writer).write(row);
        assertThatThrownBy(() -> svc.record(row)).isSameAs(failure);
    }

    @Test
    void recordDelegatesToWriter() {
        PlatformAuditLog record = new PlatformAuditLog();

        svc.record(record);

        verify(writer).write(record);
    }

    /** 这里核对事务声明，实际提交和回滚由 API 模块的 AuditTransactionIntegrationTest 覆盖。 */
    @Test
    void writerUsesRequiresNewIndependentTransaction() throws Exception {
        Method m = AuditWriter.class.getMethod("write", PlatformAuditLog.class);
        Transactional tx = m.getAnnotation(Transactional.class);

        assertThat(tx).isNotNull();
        assertThat(tx.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
    }
}
