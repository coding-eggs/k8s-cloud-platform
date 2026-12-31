package com.coding.data.mapper;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 保护安装脚本的扩容占用约束、索引名称和长期业务记录的时间字段。 */
class DatabaseSchemaTest {
    private final String schema;

    DatabaseSchemaTest() throws IOException {
        schema = new ClassPathResource("db/install.sql").getContentAsString(StandardCharsets.UTF_8)
                .replace("`", "");
    }

    @Test
    void workerClaimsStayUniqueWithoutPhysicalForeignKeys() {
        String registration = table("platform_worker_registration");
        assertThat(registration).doesNotContainIgnoringCase("FOREIGN KEY")
                .contains("PRIMARY KEY (job_id,name)", "UNIQUE KEY uk_worker_name (cluster_uid,claimed_name)",
                        "UNIQUE KEY uk_worker_ip (cluster_uid,claimed_ip)", "UNIQUE KEY uk_worker_uid (cluster_uid,node_uid)");
    }

    @Test
    void secondaryIndexNamesDistinguishUniqueConstraints() {
        Matcher keys = Pattern.compile("(?i)(?:^|,)\\s*(UNIQUE )?(?:KEY|INDEX)\\s+(\\w+)\\s*\\(")
                .matcher(schema.substring(0, schema.indexOf("INSERT INTO")));
        while (keys.find()) {
            assertThat(keys.group(2)).startsWith(keys.group(1) == null ? "idx_" : "uk_");
        }
    }

    @Test
    void databaseSuppliesTimesForNewRecordsAndKeepsNamespaceCreationBoundary() {
        for (String name : new String[]{"platform_middleware_operator", "platform_object_quota", "platform_snapshot_plan"}) {
            assertThat(table(name)).as(name).containsIgnoringCase("created_at datetime NULL DEFAULT CURRENT_TIMESTAMP");
        }
        for (String name : new String[]{"platform_permission", "platform_namespace_request", "platform_tenant_namespace",
                "platform_snapshot_plan"}) {
            assertThat(table(name)).as(name)
                    .containsIgnoringCase("updated_at datetime NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP");
        }
        assertThat(table("platform_tenant_namespace")).contains("create_time datetime DEFAULT CURRENT_TIMESTAMP");
    }

    private String table(String name) {
        int start = schema.indexOf("CREATE TABLE " + name + " (");
        assertThat(start).as(name).isNotNegative();
        return schema.substring(start, schema.indexOf(") ENGINE=", start));
    }
}
