-- MySQL 8。历史记录无法推断准确的创建/更新时间。先以 NULL 增列，再设置新写入的默认值。
-- 第二步只处理尚未设置默认值的可空 DATETIME 列。两步间中断可重跑。
-- 租户命名空间的 create_time 仍用于告警时间边界和排序，保留其名称及原值。
SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_middleware_operator' AND COLUMN_NAME = 'created_at'
), 'SELECT 1', 'ALTER TABLE platform_middleware_operator ADD COLUMN created_at DATETIME NULL DEFAULT NULL');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_middleware_operator' AND COLUMN_NAME = 'created_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_middleware_operator MODIFY COLUMN created_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_object_quota' AND COLUMN_NAME = 'created_at'
), 'SELECT 1', 'ALTER TABLE platform_object_quota ADD COLUMN created_at DATETIME NULL DEFAULT NULL');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_object_quota' AND COLUMN_NAME = 'created_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_object_quota MODIFY COLUMN created_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_namespace_request' AND COLUMN_NAME = 'updated_at'
), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN updated_at DATETIME NULL DEFAULT NULL ON UPDATE CURRENT_TIMESTAMP');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_namespace_request' AND COLUMN_NAME = 'updated_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_namespace_request MODIFY COLUMN updated_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_permission' AND COLUMN_NAME = 'updated_at'
), 'SELECT 1', 'ALTER TABLE platform_permission ADD COLUMN updated_at DATETIME NULL DEFAULT NULL ON UPDATE CURRENT_TIMESTAMP');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_permission' AND COLUMN_NAME = 'updated_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_permission MODIFY COLUMN updated_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_tenant_namespace' AND COLUMN_NAME = 'updated_at'
), 'SELECT 1', 'ALTER TABLE platform_tenant_namespace ADD COLUMN updated_at DATETIME NULL DEFAULT NULL ON UPDATE CURRENT_TIMESTAMP');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_tenant_namespace' AND COLUMN_NAME = 'updated_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_tenant_namespace MODIFY COLUMN updated_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_snapshot_plan' AND COLUMN_NAME = 'created_at'
), 'SELECT 1', 'ALTER TABLE platform_snapshot_plan ADD COLUMN created_at DATETIME NULL DEFAULT NULL');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_snapshot_plan' AND COLUMN_NAME = 'created_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_snapshot_plan MODIFY COLUMN created_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_snapshot_plan' AND COLUMN_NAME = 'updated_at'
), 'SELECT 1', 'ALTER TABLE platform_snapshot_plan ADD COLUMN updated_at DATETIME NULL DEFAULT NULL ON UPDATE CURRENT_TIMESTAMP');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_snapshot_plan' AND COLUMN_NAME = 'updated_at'
      AND COLUMN_TYPE = 'datetime' AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
), 'ALTER TABLE platform_snapshot_plan MODIFY COLUMN updated_at DATETIME NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;
