package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证安装与升级脚本中的证书权限。 */
class CertificatePermissionTest {
    @Test void installAndUpgradeExposeTheSameScopedRoutes() throws IOException {
        Path db = Path.of("../platform-data/src/main/resources/db");
        String sql = Files.readString(db.resolve("migration/V2026_12_15_1__managed_tls_certificates.sql"))
                .replace("\r", "").strip();
        String install = Files.readString(db.resolve("install.sql")).replace("\r", "");
        assertThat(install).contains(sql, "'builtin_role_admin', 'perm_res_sec_list'")
                .containsOnlyOnce("'/certificates/mount-options','POST'")
                .doesNotContain("'/certificates/**'", "'/cluster/certificates/mount-options'");
        assertThat(sql).contains("'/certificates/mount-options','POST','tenant:secret:list'",
                "rp.role_id,'perm_cert_mount_options'", "src.resource='/secrets/list' AND src.action='POST'");
        // 网关采用任一权限命中即放行的规则，确保不存在同时匹配的宽泛权限。
        List<PermissionRegistry.Rule> routes = Pattern.compile("'API',\\s*'platform-api',\\s*'([^']+)',\\s*'POST',\\s*'([^']+)'")
                .matcher(install).results()
                .map(row -> new PermissionRegistry.Rule("platform-api", "POST", row.group(1), row.group(2)))
                .toList();
        PermissionRegistry registry = new PermissionRegistry(routes);
        assertThat(registry.requiredCodes("platform-api", "POST", "/certificates/mount-options").orElseThrow())
                .containsOnly("tenant:secret:list");
        assertThat(registry.requiredCodes("platform-api", "POST", "/certificates/usages").orElseThrow())
                .containsOnly("tenant:certificate:read");
        assertThat(registry.requiredCodes("platform-api", "POST", "/cluster/certificates/usages").orElseThrow())
                .containsOnly("platform:cluster:manage");
        assertThat(sql).contains("'/certificates','VIEW','platform:page:certificate.list'",
                "'/resources/certificates','VIEW','tenant:page:certificate.list'");
        for (String path : List.of("", "/usages", "/issue", "/update", "/renew", "/delete", "/issuer", "/policy")) {
            assertThat(sql).contains("'/cluster/certificates" + path + "','POST','platform:cluster:manage'");
            if (path.equals("/issuer") || path.equals("/policy")) {
                assertThat(sql).doesNotContain("'/certificates" + path + "','POST'");
            } else {
                String right = path.isEmpty() || path.equals("/usages") ? "read" : "manage";
                assertThat(sql).contains("'/certificates" + path + "','POST','tenant:certificate:" + right + "'");
            }
        }
        String readOnly = sql.substring(sql.lastIndexOf("INSERT IGNORE INTO platform_role_permission"));
        assertThat(readOnly).contains("'tenant:secret:list'", "'perm_tenant_cert_list'", "'perm_tenant_cert_usages'")
                .doesNotContain("perm_tenant_cert_issue", "perm_tenant_cert_update", "perm_tenant_cert_delete",
                        "perm_tenant_cert_renew");
    }
}
