package com.coding.platformapi.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 旧版源码预览迁移已合并到 install.sql。校验当前空库基线及运行参数的增量升级。 */
class PipelineRunSourceMigrationTest {

    private static final Path DB = Path.of("../platform-data/src/main/resources/db");

    @Test
    void bothInstallAndUpgradeSupportParameterizedRuns() throws IOException {
        String install = Files.readString(DB.resolve("install.sql"));
        String upgrade = Files.readString(DB.resolve("migration/V2026_12_12_1__pipeline_run_parameters.sql"));
        String table = install.substring(install.indexOf("CREATE TABLE `platform_pipeline_run`"),
                install.indexOf("CREATE TABLE `platform_pipeline_run_log`"));
        assertThat(table).contains("`source_json`");
        for (String column : Set.of("parameters_json", "deploy_status", "deploy_message", "deploy_execution_id")) {
            assertThat(table).contains("`" + column + "`");
            assertThat(upgrade).contains("ADD COLUMN " + column);
        }
        assertThat(upgrade).contains("information_schema.COLUMNS", "TABLE_NAME = 'platform_pipeline_run'",
                "COLUMN_NAME = 'parameters_json'", "'/pipeline/run/refs', 'POST'", "'tenant:pipeline:run'",
                "WHERE rp.permission_id = 'perm_pipeline_run'", "'perm_pipeline_runrefs'", "NOT EXISTS");
    }

    @ParameterizedTest
    @CsvSource({"preview,runpreview", "diff,rundiff", "diff/file,runpatch", "refs,runrefs"})
    void sourceEndpointsHaveTheSamePermissionAndRolesAsRun(String path, String suffix) throws IOException {
        String install = Files.readString(DB.resolve("install.sql"));
        String id = "perm_pipeline_" + suffix;
        assertThat(install).contains("'" + id + "', 'API', 'platform-api', '/pipeline/run/" + path
                + "', 'POST', 'tenant:pipeline:run'");
        assertThat(roles(install, id)).isNotEmpty().isEqualTo(roles(install, "perm_pipeline_run"));
    }

    private static Set<String> roles(String sql, String permission) {
        return Pattern.compile("'([^']+)', '" + permission + "'\\)").matcher(sql).results()
                .map(match -> match.group(1)).collect(Collectors.toSet());
    }
}
