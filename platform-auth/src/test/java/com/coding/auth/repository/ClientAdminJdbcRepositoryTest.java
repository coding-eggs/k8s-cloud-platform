package com.coding.auth.repository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 用独立的 H2 内存库验证管理端的客户端排序、删除范围及失败顺序。 */
class ClientAdminJdbcRepositoryTest {
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final ClientAdminJdbcRepository repository = new ClientAdminJdbcRepository(db);

    @BeforeEach
    void registerClients() {
        db.execute("""
                CREATE TABLE oauth2_registered_client (
                    id VARCHAR(100) PRIMARY KEY, client_id VARCHAR(100) NOT NULL, client_id_issued_at TIMESTAMP NOT NULL
                )
                """);
        // 让签发时间顺序与插入顺序、主键顺序都不同，并区分内部 id 与对外的 client_id。
        db.update("""
                INSERT INTO oauth2_registered_client (id, client_id, client_id_issued_at)
                VALUES ('a', 'client-a', '2026-01-02 00:00:00'), ('b', 'client-b', '2026-01-01 00:00:00')
                """);
    }

    @AfterEach
    void closeDatabase() {
        source.destroy();
    }

    @Test
    void listsInternalIdsInIssueTimeOrder() {
        assertThat(repository.listIds()).containsExactly("b", "a");
    }

    @Test
    void deletesAllConsentsForOnlyTheSelectedClient() {
        db.execute("""
                CREATE TABLE oauth2_authorization_consent (
                    registered_client_id VARCHAR(100), principal_name VARCHAR(200),
                    PRIMARY KEY (registered_client_id, principal_name)
                )
                """);
        db.update("""
                INSERT INTO oauth2_authorization_consent (registered_client_id, principal_name)
                VALUES ('b', 'user-1'), ('b', 'user-2'), ('a', 'user-1')
                """);

        repository.deleteById("b");

        assertThat(repository.listIds()).containsExactly("a");
        assertThat(db.queryForList("SELECT registered_client_id FROM oauth2_authorization_consent", String.class))
                .containsExactly("a");
    }

    /** 故意不创建授权同意表，使第一条删除失败，验证异常向上传播且未删除客户端。 */
    @Test
    void failedConsentCleanupLeavesRegistrationUntouched() {
        assertThatThrownBy(() -> repository.deleteById("b")).isInstanceOf(DataAccessException.class);
        assertThat(repository.listIds()).containsExactly("b", "a");
    }
}
