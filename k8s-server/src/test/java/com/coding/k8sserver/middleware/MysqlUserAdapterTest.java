package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

/** 验证 MySQL 用户管理的 SQL 转义、账号保护以及标准输入中的敏感内容不会被错误消息回显。 */
class MysqlUserAdapterTest {

    @Test
    void createStatementGrantsTheMappedRole() {
        assertThat(MysqlUserAdapter.createSql("alice", "Rw-pass-123", "读写"))
                .contains("CREATE USER 'alice'@'%' IDENTIFIED BY 'Rw-pass-123'")
                .contains("GRANT ALL PRIVILEGES ON *.* TO 'alice'@'%'");
        assertThat(MysqlUserAdapter.createSql("bob", "pw-123456", "只读"))
                .contains("GRANT SELECT ON *.* TO 'bob'@'%'");
    }

    @Test
    void dropStatementTargetsHostPercent() {
        assertThat(MysqlUserAdapter.dropSql("alice")).isEqualTo("DROP USER 'alice'@'%'");
    }

    @Test
    void alterStatementsArePerUser() {
        assertThat(MysqlUserAdapter.alterPasswordSql("alice", "pw-123456"))
                .isEqualTo("ALTER USER 'alice'@'%' IDENTIFIED BY 'pw-123456'");
    }

    @Test
    void quotesCannotEscapeTheStringLiteral() {
        // 口令里的单引号与反斜杠都要被吃掉，否则就是一条注入语句
        String sql = MysqlUserAdapter.alterPasswordSql("alice", "a'b\\c");
        assertThat(sql).doesNotContain("'a'b");
        assertThat(sql).contains("a''b");
    }

    @Test
    void refusesDroppingOrOverwritingBuiltinAndSystemUsers() {
        assertThatThrownBy(() -> MysqlUserAdapter.requireNotBuiltin("root"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("内置账号");
        assertThatThrownBy(() -> MysqlUserAdapter.requireNotBuiltin("mysql.sys"))
                .hasMessageContaining("系统账号");
    }

    @Test
    void parsesTheUserListOutput() {
        assertThat(MysqlUserAdapter.parseUsers("root\nalice\nmysql.sys\n\nbob"))
                .containsExactly("root", "alice", "bob");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void mysqlFailureDoesNotEchoEitherPasswordOrSql(CapturedOutput output) throws IOException {
        MiddlewareUserRef ref = new MiddlewareUserRef("orders", "demo", "id");
        try (KubernetesApiFixture api = new KubernetesApiFixture();
             MockedStatic<PodExec> exec = mockStatic(PodExec.class)) {
            String root = Base64.getEncoder().encodeToString("private-root".getBytes(StandardCharsets.UTF_8));
            api.get("/api/v1/namespaces/demo/secrets/orders-secrets",
                    new SecretBuilder().addToData("root", root).build());
            exec.when(() -> PodExec.run(eq(api.client), eq("demo"), eq("orders-mysql-0"), eq("mysql"),
                    anyString(), any(String[].class))).thenThrow(new CloudPlatformException(5000,
                    "private-root CREATE USER 'alice' IDENTIFIED BY 'private-login'"));
            assertThatThrownBy(() -> new MysqlUserAdapter().create(api.client, ref, "alice", "private-login", "只读"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("MySQL")
                    .hasMessageNotContaining("private-").hasMessageNotContaining("CREATE USER");
        }
        assertThat(output.getAll()).doesNotContain("private-root", "private-login", "CREATE USER");
    }
}
