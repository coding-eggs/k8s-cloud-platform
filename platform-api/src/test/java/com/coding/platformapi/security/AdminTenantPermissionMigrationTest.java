package com.coding.platformapi.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 防止管理员切入租户后缺少业务权限，或升级时扩大其他角色的授权。 */
class AdminTenantPermissionMigrationTest {
    private static final Path DB = Path.of("../platform-data/src/main/resources/db");
    private static final Path MIGRATION = DB.resolve("migration/V2026_12_30_1__admin_tenant_terminal_certificates.sql");

    @Test
    void installAndRepeatedUpgradeGrantOnlyTenantTerminalAndCertificatesToPlatformAdmin() throws IOException {
        String sql = Files.readString(MIGRATION).replace("\r", "").strip();
        String install = Files.readString(DB.resolve("install.sql")).replace("\r", "");
        assertThat(install).containsOnlyOnce(sql);
        try (SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true)) {
            JdbcTemplate db = new JdbcTemplate(source);
            // 复用旧库的权限定义，并保留管理员已获授权和自定义角色的原绑定。
            seedPreviousGrants(db);
            db.execute(sql);
            db.execute(sql);

            List<String> permissions = db.queryForList("""
                    select permission_id from platform_role_permission where role_id='builtin_role_admin' and id <> 'admin-exec'
                    """, String.class);
            assertThat(permissions).containsExactlyInAnyOrder(
                    "perm_tenant_pod_exec", "perm_tenant_cert_page", "perm_tenant_cert_list", "perm_tenant_cert_usages",
                    "perm_tenant_cert_issue", "perm_tenant_cert_update", "perm_tenant_cert_renew", "perm_tenant_cert_delete");
            // 原绑定 ID 不被替换，其他角色没有新增权限。
            List<String> retained = db.queryForList("""
                    select id from platform_role_permission
                    where role_id <> 'builtin_role_admin' or permission_id='perm_platform_pod_exec'
                    """, String.class);
            assertThat(retained).containsExactlyInAnyOrder("admin-exec", "custom-exec");
        }
    }

    private static void seedPreviousGrants(JdbcTemplate db) throws IOException {
        db.execute("""
                create table platform_role(id varchar(64) primary key, code varchar(64), scope varchar(16),
                    built_in tinyint, deleted_at timestamp)
                """);
        db.execute("""
                create table platform_permission(id varchar(64) primary key, domain varchar(32), service varchar(32),
                    resource varchar(64), action varchar(32), code varchar(128), description varchar(255), deleted_at timestamp)
                """);
        db.execute("""
                create table platform_role_permission(id varchar(64) primary key, role_id varchar(64),
                    permission_id varchar(64), unique(role_id, permission_id))
                """);
        db.execute("""
                insert into platform_role values ('builtin_role_admin','admin','PLATFORM',1,null),
                    ('builtin_role_tenant_admin','tenant-admin','TENANT',1,null), ('custom','viewer','PLATFORM',0,null)
                """);
        // 仅执行各旧脚本首条权限定义，跳过历史角色绑定和集群 RBAC 模板变更。
        for (String script : List.of("V2026_12_15_1__managed_tls_certificates.sql",
                "V2026_12_21_1__terminal_and_app_permissions.sql", "V2026_12_21_4__secret_reveal.sql")) {
            String migration = Files.readString(DB.resolve("migration").resolve(script));
            String definitions = migration.substring(0, migration.indexOf(';'));
            db.execute(definitions);
        }
        db.execute("""
                insert into platform_permission(id,service,code) values
                    ('perm_member_manage_self','platform-api','tenant:member:manage'),
                    ('custom-cert','platform-api','tenant:certificate:manage')
                """);
        db.execute("""
                insert into platform_role_permission values ('admin-exec','builtin_role_admin','perm_platform_pod_exec'),
                    ('custom-exec','custom','perm_tenant_pod_exec')
                """);
    }
}
