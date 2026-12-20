-- Webhook 维护单独授权，限平台管理员。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_cluster_hook_preview', 'API', 'platform-api', '/cluster/admission-webhooks/preview', 'POST', 'platform:cluster:manage', '查看准入 Webhook 配置与影响范围'),
  ('perm_cluster_hook_change', 'API', 'platform-api', '/cluster/admission-webhooks/change', 'POST', 'platform:cluster:webhook:manage', '维护准入 Webhook')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_cluster_hook_preview', 'builtin_role_admin', 'perm_cluster_hook_preview'),
  ('rp_cluster_hook_change', 'builtin_role_admin', 'perm_cluster_hook_change');
