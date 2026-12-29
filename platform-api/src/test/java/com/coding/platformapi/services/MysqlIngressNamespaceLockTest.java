package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 模拟同一 JDBC 连接上申请、执行和释放三个阶段，验证双重故障的优先级。 */
@ExtendWith(OutputCaptureExtension.class)
class MysqlIngressNamespaceLockTest {
    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement acquire = mock(PreparedStatement.class);
    private final PreparedStatement release = mock(PreparedStatement.class);
    private final ResultSet acquired = mock(ResultSet.class);
    private final MysqlIngressNamespaceLock lock = new MysqlIngressNamespaceLock(source);

    @BeforeEach
    void connect() throws SQLException {
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement("SELECT GET_LOCK(?, ?)")).thenReturn(acquire);
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(release);
        when(acquire.executeQuery()).thenReturn(acquired);
        when(acquired.next()).thenReturn(true);
        when(acquired.getInt(1)).thenReturn(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releaseFailureCannotReplaceOriginalFailure(boolean serious, CapturedOutput output) throws SQLException {
        when(release.execute()).thenThrow(new SQLException("private-sql"));
        CloudPlatformException rejected = new CloudPlatformException(10054, "端口冲突");
        Error error = new AssertionError("business-error");
        Throwable original = serious ? error : rejected;
        assertThatThrownBy(() -> lock.run("c", "ns", () -> {
            if (serious) {
                throw error;
            }
            throw rejected;
        })).isSameAs(original);
        assertThat(original.getSuppressed()).isEmpty();
        assertThat(output.getAll()).contains("释放", "SQLException").doesNotContain("private-sql");
        InOrder order = inOrder(acquire, release, connection);
        order.verify(acquire).executeQuery();
        order.verify(release).execute();
        order.verify(connection).close();
    }

    @Test
    void successfulCallbackIsNeverRepeatedWhenUnlockFails(CapturedOutput output) throws SQLException {
        AtomicInteger writes = new AtomicInteger();
        when(release.execute()).thenThrow(new SQLException("private-sql"));
        assertThatThrownBy(() -> lock.run("c", "ns", writes::incrementAndGet))
                .isInstanceOfSatisfying(CloudPlatformException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(5000);
                    assertThat(failure.getMsg()).contains("释放").doesNotContain("获取", "private-sql");
                });
        assertThat(writes).hasValue(1);
        verify(release).execute();
        verify(connection).close();
        assertThat(output.getAll()).doesNotContain("private-sql");
    }

    @Test
    void failureBeforeLockDoesNotExecuteOrRelease(CapturedOutput output) throws SQLException {
        AtomicInteger writes = new AtomicInteger();
        when(acquire.executeQuery()).thenThrow(new SQLException("private-sql"));
        assertThatThrownBy(() -> lock.run("c", "ns", writes::incrementAndGet))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("获取")
                .hasMessageNotContaining("private-sql");
        assertThat(writes).hasValue(0);
        verify(release, never()).execute();
        verify(connection).close();
        assertThat(output.getAll()).doesNotContain("private-sql");
    }

    @Test
    void timeoutKeepsOriginalContentionMessage() throws SQLException {
        when(acquired.getInt(1)).thenReturn(0);
        AtomicInteger writes = new AtomicInteger();
        assertThatThrownBy(() -> lock.run("c", "ns", writes::incrementAndGet))
                .hasMessageContaining("正在被其他发布同步");
        assertThat(writes).hasValue(0);
        verify(acquire).setInt(2, 30);
        verify(release, never()).execute();
        verify(connection).close();
    }

    /** 清理阶段即使遇到 Error 也不能覆盖业务失败。业务成功时仍然向上抛出 Error。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void releaseErrorNeverHidesAnEarlierFailure(boolean successful, CapturedOutput output) throws SQLException {
        Error error = new AssertionError("private-release");
        when(release.execute()).thenThrow(error);
        CloudPlatformException prior = new CloudPlatformException(10054, "端口冲突");
        assertThatThrownBy(() -> lock.run("c", "ns", () -> {
            if (!successful) {
                throw prior;
            }
        })).isSameAs(successful ? error : prior);
        verify(connection).close();
        assertThat(output.getAll()).doesNotContain("private-release");
    }

    /** 回调已提交时关闭连接失败，不能误报获取锁失败或再次执行回调。 */
    @Test
    void closeFailurePreservesTheCompletedStage(CapturedOutput output) throws SQLException {
        doThrow(new SQLException("private-close")).when(connection).close();
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> lock.run("c", "ns", calls::incrementAndGet))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("已执行")
                .hasMessageContaining("关闭").hasMessageNotContaining("获取").hasMessageNotContaining("private-");
        verify(release).execute();
        assertThat(calls).hasValue(1);
        assertThat(output.getAll()).doesNotContain("private-close");
    }
}
