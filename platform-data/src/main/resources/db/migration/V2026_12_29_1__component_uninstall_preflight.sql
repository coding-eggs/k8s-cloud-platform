-- 只读预检复用组件管理权限，服务层另行核对平台视图和管理员身份。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_component_uninstall_check', 'API', 'platform-api', '/cluster/components/uninstall/preflight', 'POST', 'platform:cluster:manage', '预检集群组件卸载归属、占用和影响范围')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_component_uninstall_check', 'builtin_role_admin', 'perm_component_uninstall_check');
