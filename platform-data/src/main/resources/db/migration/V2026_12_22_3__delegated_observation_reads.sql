-- 平台管理员切入租户时只用租户读取权限，保持页面与接口一致。
INSERT IGNORE INTO platform_role_permission (id,role_id,permission_id)
SELECT REPLACE(UUID(),'-',''), page.role_id, api.id
FROM platform_role_permission page
JOIN platform_permission api ON
    (page.permission_id='perm_page_alert' AND api.code='tenant:alert:list')
 OR (page.permission_id='perm_tenant_page_trace' AND api.code IN ('tenant:trace:search','tenant:trace:get'))
WHERE page.role_id='builtin_role_admin' AND api.domain='API';
