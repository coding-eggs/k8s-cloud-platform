package com.coding.platformapi.security;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 总览、概览计数卡和集群详情端点的权限行护栏（表驱动授权：漏一行 platform-api 启动即 fail-closed；
 * 漏绑角色则该角色 403）。
 */
class OverviewPermissionMigrationTest {

    // 历史概览权限已经合并至全新安装基线。
    private static final Path DB = Path.of("../platform-data/src/main/resources/db");
    private static final Path SQL = DB.resolve("install.sql");

    private static final String[][] ROWS = {
            // id, resource, action, code, roles...
            {"perm_component_uninstall_check", "/cluster/components/uninstall/preflight", "POST",
                    "platform:cluster:manage", "builtin_role_admin"},
            {"perm_res_sc_options", "/storageclasses/options", "POST", "tenant:pvc:list",
                    "builtin_role_admin", "builtin_role_tenant_admin", "builtin_role_tenant_member"},
            {"perm_cluster_policy_list", "/cluster/admission-policies", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_cluster_policy_preview", "/cluster/admission-policies/preview", "POST", "platform:cluster:policy:manage", "builtin_role_admin"},
            {"perm_cluster_policy_change", "/cluster/admission-policies/change", "POST", "platform:cluster:policy:manage", "builtin_role_admin"},
            {"perm_cluster_hook_preview", "/cluster/admission-webhooks/preview", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_cluster_hook_change", "/cluster/admission-webhooks/change", "POST", "platform:cluster:webhook:manage", "builtin_role_admin"},
            {"perm_cluster_admission_hooks", "/cluster/admission-webhooks", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_cluster_crd_list", "/cluster/crds", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_cluster_crd_instances", "/cluster/crds/instances", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_cluster_crd_yaml", "/cluster/crds/yaml", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_overview_platform", "/overview/platform", "POST", "platform:overview:view", "builtin_role_admin"},
            {"perm_cluster_summary", "/cluster/summary", "POST", "platform:cluster:manage", "builtin_role_admin"},
            {"perm_ns_summary", "/namespace/summary", "POST", "platform:allocation:list", "builtin_role_admin"},
            {"perm_tenant_summary_self", "/tenant/overview/summary", "POST", "tenant:overview:view",
                    "builtin_role_admin", "builtin_role_tenant_admin", "builtin_role_tenant_member"},
            {"perm_tenant_summary_proxy", "/tenant/overview/summary", "POST", "platform:allocation:list", "builtin_role_admin"},
            {"perm_node_podstat", "/nodes/{name}/podstat", "GET", "platform:cluster:manage", "builtin_role_admin"},
    };

    @Test
    void everyRowPresentAndBound() throws Exception {
        String sql = Files.readString(SQL);
        for (String[] r : ROWS) {
            assertThat(sql).as("权限行 " + r[0])
                    .containsPattern(Pattern.quote("'" + r[0] + "'") + "\\s*,\\s*'API'\\s*,\\s*'platform-api'\\s*,\\s*"
                            + Pattern.quote("'" + r[1] + "'") + "\\s*,\\s*'" + r[2] + "'\\s*,\\s*"
                            + Pattern.quote("'" + r[3] + "'"));
            List<String> roles = Pattern.compile("'(builtin_role_\\w+)'\\s*,\\s*'" + r[0] + "'")
                    .matcher(sql).results().map(m -> m.group(1)).toList();
            assertThat(roles).as(r[0]).containsExactlyInAnyOrder(Arrays.copyOfRange(r, 4, r.length));
        }
    }

    @Test
    void clusterTabMigrationsMatchBootstrap() throws Exception {
        String sql = Files.readString(SQL);
        for (String migration : new String[]{"V2026_12_16_5__cluster_admission_webhooks.sql",
                "V2026_12_16_6__cluster_custom_resources.sql", "V2026_12_16_7__admission_webhook_maintenance.sql",
                "V2026_12_17_1__native_admission_policies.sql",
                "V2026_12_29_1__component_uninstall_preflight.sql"}) {
            String script = Files.readString(DB.resolve("migration").resolve(migration));
            List<String> rows = script.lines().map(String::strip).filter(l -> l.startsWith("('")).toList();
            int expectedRows = migration.contains("admission_webhooks") || migration.contains("uninstall_preflight")
                    ? 2 : migration.contains("maintenance") ? 4 : 6;
            assertThat(rows).hasSize(expectedRows);
            for (String row : rows) {
                assertThat(sql).containsOnlyOnce(row.substring(0, row.lastIndexOf(')') + 1));
            }
            assertThat(script).doesNotContain("tenant:", "builtin_role_tenant");
        }
    }

    /** 在同一数据库连续执行增量脚本，管理员只能得到一条绑定，既有的租户权限保持不变。 */
    @Test
    void uninstallPreflightMigrationIsIdempotentAndOnlyGrantsAdmin() throws Exception {
        String sql = Files.readString(DB.resolve("migration/V2026_12_29_1__component_uninstall_preflight.sql"));
        try (SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true)) {
            JdbcTemplate db = new JdbcTemplate(source);
            db.execute("""
                    create table platform_permission(id varchar(64) primary key, domain varchar(32), service varchar(32),
                      resource varchar(64), action varchar(32), code varchar(128), description varchar(255))
                    """);
            db.execute("""
                    create table platform_role_permission(id varchar(64) primary key, role_id varchar(64),
                      permission_id varchar(64), unique(role_id, permission_id))
                    """);
            db.execute("insert into platform_role_permission values ('existing','builtin_role_tenant_admin','other')");
            db.execute(sql);
            db.execute(sql);

            assertThat(db.queryForList("""
                    select rp.role_id from platform_role_permission rp
                      join platform_permission p on p.id = rp.permission_id
                    where p.service = 'platform-api' and p.resource = '/cluster/components/uninstall/preflight'
                      and p.action = 'POST' and p.code = 'platform:cluster:manage'
                    """, String.class)).containsExactly("builtin_role_admin");
            assertThat(db.queryForList("select permission_id from platform_role_permission", String.class))
                    .containsExactlyInAnyOrder("other", "perm_component_uninstall_check");
        }
    }

    @Test
    void noRoleBindingToUnknownPermission() throws Exception {
        String sql = Files.readString(SQL);
        List<String> permissions = Pattern.compile("\\('([\\w-]+)'\\s*,\\s*'(?:API|Page|Button)'")
                .matcher(sql).results().map(m -> m.group(1)).toList();
        List<String> bound = Pattern.compile("'builtin_role_\\w+'\\s*,\\s*'(perm_\\w+)'")
                .matcher(sql).results().map(m -> m.group(1)).distinct().toList();
        assertThat(bound).isNotEmpty();
        assertThat(permissions).containsAll(bound);
    }
}
