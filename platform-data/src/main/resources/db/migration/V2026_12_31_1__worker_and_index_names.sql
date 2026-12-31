-- MySQL 8。先核对扩容主机均有父任务。数据库客户端须在出错时停止。
-- 自动生成的约束名可能因环境而异，仅移除指向本库扩容任务 job_id 的单列外键。
SET @worker_fk = (
    SELECT CONSTRAINT_NAME FROM information_schema.KEY_COLUMN_USAGE
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_worker_registration'
      AND REFERENCED_TABLE_SCHEMA = DATABASE()
    GROUP BY CONSTRAINT_NAME
    HAVING COUNT(*) = 1 AND MAX(COLUMN_NAME) = 'job_id'
       AND MAX(REFERENCED_TABLE_NAME) = 'platform_worker_expansion' AND MAX(REFERENCED_COLUMN_NAME) = 'job_id'
);
SET @ddl = IF(@worker_fk IS NULL, 'SELECT 1',
    CONCAT('ALTER TABLE platform_worker_registration DROP FOREIGN KEY `', REPLACE(@worker_fk, '`', '``'), '`'));
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

-- 只重命名已知列顺序和唯一性的旧索引。保留所有索引及业务唯一约束。
SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'event_id,id',
        'ALTER TABLE platform_alert_handling RENAME INDEX `ix_alert_handling` TO `idx_alert_handling`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_alert_handling' AND INDEX_NAME = 'ix_alert_handling'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'tenant_id,applicant,created_at',
        'ALTER TABLE platform_namespace_request RENAME INDEX `ix_ns_req` TO `idx_ns_req`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_namespace_request' AND INDEX_NAME = 'ix_ns_req'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'allocation_id',
        'ALTER TABLE platform_namespace_request RENAME INDEX `ix_alloc_req` TO `idx_alloc_req`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_namespace_request' AND INDEX_NAME = 'ix_alloc_req'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 0 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'service_account',
        'ALTER TABLE platform_tenant RENAME INDEX `code` TO `uk_service_account`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_tenant' AND INDEX_NAME = 'code'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 0 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'username',
        'ALTER TABLE platform_user RENAME INDEX `username` TO `uk_username`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_user' AND INDEX_NAME = 'username'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'cluster_id,started_at',
        'ALTER TABLE platform_worker_expansion RENAME INDEX `ix_worker_cluster` TO `idx_worker_cluster`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_worker_expansion' AND INDEX_NAME = 'ix_worker_cluster'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;

SET @ddl = (
    SELECT IF(MAX(NON_UNIQUE) = 1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'phase,job_id',
        'ALTER TABLE platform_worker_registration RENAME INDEX `ix_worker_phase` TO `idx_worker_phase`', 'SELECT 1')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'platform_worker_registration' AND INDEX_NAME = 'ix_worker_phase'
);
PREPARE change_stmt FROM @ddl;
EXECUTE change_stmt;
DEALLOCATE PREPARE change_stmt;
