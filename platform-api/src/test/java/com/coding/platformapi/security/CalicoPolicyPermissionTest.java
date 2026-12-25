package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.platformapi.controllers.CalicoController;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证安装与升级脚本中的网络策略权限。 */
class CalicoPolicyPermissionTest {
    @Test void migrationAndBootstrapCoverTheSameControllerRoutesAndOnlyGrantPlatformPermissions() throws Exception {
        Path db = Path.of("../platform-data/src/main/resources/db");
        String migration = Files.readString(db.resolve("migration/V2026_12_16_2__calico_host_security.sql"));
        String install = Files.readString(db.resolve("install.sql"));
        List<String> rows = migration.lines().filter(l -> l.stripLeading().startsWith("('")).toList();
        assertThat(rows).hasSize(36);
        for (String row : rows) {
            assertThat(install).containsOnlyOnce(row.substring(0, row.lastIndexOf(')') + 1));
        }
        assertThat(migration).doesNotContain("tenant:", "builtin_role_tenant");
        List<PermissionRegistry.Rule> routes = Pattern.compile("'API',\\s*'platform-api',\\s*'([^']+)',\\s*'([^']+)',\\s*'([^']+)'")
                .matcher(install).results().map(m -> new PermissionRegistry.Rule("platform-api", m.group(2),
                        m.group(1), m.group(3))).toList();
        PermissionRegistry registry = new PermissionRegistry(routes);
        int count = 0;
        for (Method method : CalicoController.class.getDeclaredMethods()) {
            RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
            if (mapping == null || mapping.value().length == 0) {
                continue;
            }
            String path = mapping.value()[0];
            if (!path.startsWith("/globalnetworkpolicy") && !path.startsWith("/hostendpoint")) {
                continue;
            }
            count++;
            Set<String> codes = registry.requiredCodes("platform-api", mapping.method()[0].name(),
                    "/calico" + path.replace("{name}", "default.policy")).orElseThrow();
            assertThat(codes).containsOnly("platform:cluster:manage");
        }
        assertThat(count).isEqualTo(12);
    }
}
