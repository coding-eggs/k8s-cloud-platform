package com.coding.common.models.k8s;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证运行历史、清理重试与异常日志各自允许保留的信息。 */
class SnapshotRunMessagesTest {
    @Test
    void timeoutPreservesOnlyRecognizedWaitingReasons() {
        String timeout = SnapshotRunMessages.timeout(SnapshotRunMessages.IMAGE_PENDING);
        assertThat(timeout).contains("等待集群结果超时", "镜像");
        assertThat(SnapshotRunMessages.display(timeout)).isEqualTo(timeout);
        assertThat(SnapshotRunMessages.display(timeout + " private diagnostic")).isEqualTo("等待集群结果超时");
        assertThat(SnapshotRunMessages.timeout(null)).isEqualTo("等待集群结果超时");
    }

    @Test
    void cleanupKeepsTheOriginalExitCodeAndReplacesEarlierCleanupDetails() {
        String failed = SnapshotRunMessages.readerFailure(7);
        String retry = SnapshotRunMessages.withCleanup(failed + " private reason", false, "private diagnostic");
        assertThat(retry).contains("退出码 7", "清理待重试").doesNotContain("private");
        assertThat(SnapshotRunMessages.display(retry)).isEqualTo(retry);
        String review = SnapshotRunMessages.withCleanup(retry, true, SnapshotRunMessages.UNPROVEN);
        assertThat(review).contains("退出码 7", "人工核对", "保留资源").doesNotContain("待重试");
        assertThat(SnapshotRunMessages.outcome(review)).isEqualTo(failed);
        assertThat(SnapshotRunMessages.display(review)).isEqualTo(review);
    }

    @ParameterizedTest
    @ValueSource(strings = {"private detail", "验证容器读取失败，退出码 42private", "验证容器读取失败，退出码 private",
            "快照已就绪 private", "源快照未就绪\nprivate", "验证 Pod 失败：private"})
    void unrecognizedHistoryCannotPassBySharingAPrefix(String text) {
        assertThat(SnapshotRunMessages.display(text)).isNotBlank().doesNotContain("private");
        assertThat(SnapshotRunMessages.noticeError(text)).isEqualTo(SnapshotRunMessages.DELIVERY_FAILED);
    }

    @Test
    void diagnosticStackRetainsLocationWithoutCopyingOriginalExceptionMessages() {
        Exception original = new IllegalStateException("private cause", new IllegalArgumentException("nested detail"));
        original.addSuppressed(new Exception("suppressed detail"));
        Exception sanitized = SnapshotRunMessages.forLog(original);
        assertThat(sanitized.getMessage()).isEqualTo(IllegalStateException.class.getName());
        assertThat(sanitized.getStackTrace()).isEqualTo(original.getStackTrace());
        assertThat(sanitized.getCause()).isNull();
        assertThat(sanitized.getSuppressed()).isEmpty();
    }
}
