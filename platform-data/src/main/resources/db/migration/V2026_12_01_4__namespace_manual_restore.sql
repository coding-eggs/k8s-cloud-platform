INSERT INTO platform_permission(id,domain,service,resource,action,code,description)
VALUES ('perm_ns_recovery_restore','API','platform-api','/namespace-requests/restore','POST','platform:namespace:reclaim','恢复主动回收的命名空间')
ON DUPLICATE KEY UPDATE code=VALUES(code);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('rn_',MD5(CONCAT(rp.role_id,'perm_ns_recovery_restore'))),rp.role_id,'perm_ns_recovery_restore'
FROM platform_role_permission rp JOIN platform_permission p ON p.id=rp.permission_id
WHERE p.service='platform-api' AND p.resource='/namespace-requests/stop' AND p.action='POST';
