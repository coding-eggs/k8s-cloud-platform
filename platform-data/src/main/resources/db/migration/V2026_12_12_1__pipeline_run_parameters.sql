-- MySQL 8。历史运行的参数和自动发布状态留空。整组列和索引在一次 ALTER 中创建。
SET @run_parameters_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_pipeline_run' AND COLUMN_NAME = 'parameters_json'
), 'SELECT 1', 'ALTER TABLE platform_pipeline_run
    ADD COLUMN parameters_json MEDIUMTEXT NULL COMMENT ''单次运行参数和可选的自动发布目标'',
    ADD COLUMN deploy_status VARCHAR(16) NULL COMMENT ''WAITING / DEPLOYING / SUCCEEDED / FAILED / SKIPPED'',
    ADD COLUMN deploy_message VARCHAR(512) NULL,
    ADD COLUMN deploy_execution_id BIGINT NULL,
    ADD INDEX idx_run_deploy (deploy_status, status)');
PREPARE run_parameters_stmt FROM @run_parameters_ddl;
EXECUTE run_parameters_stmt;
DEALLOCATE PREPARE run_parameters_stmt;

INSERT IGNORE INTO platform_permission (id, domain, service, resource, action, code, description)
VALUES ('perm_pipeline_runrefs', 'API', 'platform-api', '/pipeline/run/refs', 'POST',
        'tenant:pipeline:run', '列出流水线 Git 节点的远程分支和标签');

INSERT INTO platform_role_permission (id, role_id, permission_id)
SELECT REPLACE(UUID(), '-', ''), rp.role_id, 'perm_pipeline_runrefs'
FROM platform_role_permission rp
WHERE rp.permission_id = 'perm_pipeline_run'
  AND NOT EXISTS (SELECT 1 FROM platform_role_permission existing
                  WHERE existing.role_id = rp.role_id AND existing.permission_id = 'perm_pipeline_runrefs');
