SET @ddl := IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='platform_namespace_request' AND column_name='reviewed_at'), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN reviewed_at DATETIME(3)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='platform_namespace_request' AND column_name='execution_error'), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN execution_error VARCHAR(1000)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='platform_namespace_request' AND column_name='executor'), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN executor VARCHAR(255)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='platform_namespace_request' AND column_name='source_request_id'), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN source_request_id VARCHAR(64)');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='platform_namespace_request' AND column_name='previous_expires_at'), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN previous_expires_at BIGINT');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @ddl := IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='platform_namespace_request' AND column_name='execution_attempt'), 'SELECT 1', 'ALTER TABLE platform_namespace_request ADD COLUMN execution_attempt INT NOT NULL DEFAULT 0');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

INSERT INTO platform_permission(id,domain,service,resource,action,code,description)
VALUES ('perm_ns_req_withdraw','API','platform-api','/namespace-requests/withdraw','POST','tenant:namespace:request','撤回本人的待审批申请')
ON DUPLICATE KEY UPDATE code=VALUES(code);
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('rn_',MD5(CONCAT(rp.role_id,'perm_ns_req_withdraw'))),rp.role_id,'perm_ns_req_withdraw'
FROM platform_role_permission rp JOIN platform_permission p ON p.id=rp.permission_id
WHERE p.service='platform-api' AND p.resource='/namespace-requests/submit' AND p.action='POST';
