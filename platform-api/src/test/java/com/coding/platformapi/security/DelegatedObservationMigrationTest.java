package com.coding.platformapi.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证代管观测相关的授权范围。 */
class DelegatedObservationMigrationTest {
    @Test
    void grantsOnlyAdminPageCorrespondingReadsAndIsIdempotent() throws Exception {
        Path dir = Path.of("../platform-data/src/main/resources/db");
        String sql = Files.readString(dir.resolve("migration/V2026_12_22_3__delegated_observation_reads.sql")).strip();
        assertThat(Files.readString(dir.resolve("install.sql"))).contains(sql);
        JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"));
        db.execute("create table platform_permission(id varchar(64), domain varchar(20), code varchar(64))");
        db.execute("create table platform_role_permission(id varchar(64),role_id varchar(64),permission_id varchar(64), unique(role_id,permission_id))");
        db.execute("""
                insert into platform_permission values
                ('a','API','tenant:alert:list'), ('b','API','tenant:trace:search'),
                ('c','API','tenant:trace:get'), ('d','API','platform:trace:get')
                """);
        db.execute("""
                insert into platform_role_permission values
                ('1','builtin_role_admin','perm_page_alert'), ('2','custom','perm_page_alert')
                """);
        db.execute(sql);
        assertThat(db.queryForList("select permission_id from platform_role_permission where id not in ('1','2')", String.class))
                .containsExactly("a");
        db.execute("insert into platform_role_permission values ('3','builtin_role_admin','perm_tenant_page_trace')");
        db.execute(sql);
        db.execute(sql);
        assertThat(db.queryForList("select permission_id from platform_role_permission where id not in ('1','2','3')", String.class))
                .containsExactlyInAnyOrder("a", "b", "c");
    }
}
