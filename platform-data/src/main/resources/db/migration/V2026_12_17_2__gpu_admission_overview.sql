ALTER TABLE platform_gpu_admission_member
  ADD COLUMN `sync_owner` varchar(36) DEFAULT NULL,
  ADD COLUMN `sync_until` datetime(3) DEFAULT NULL;

INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_gpu_hook_entry', 'API', 'platform-api', '/cluster/gpu-admission/entry', 'POST', 'platform:cluster:manage', '读取 GPU 准入入口'),
  ('perm_gpu_hook_inspect', 'API', 'platform-api', '/cluster/gpu-admission/inspect', 'POST', 'platform:cluster:manage', '查询 GPU 准入 Webhook'),
  ('perm_gpu_hook_sync', 'API', 'platform-api', '/cluster/gpu-admission/sync', 'POST', 'platform:cluster:webhook:manage', '同步 GPU 准入地址')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_gpu_hook_entry', 'builtin_role_admin', 'perm_gpu_hook_entry'),
  ('rp_gpu_hook_inspect', 'builtin_role_admin', 'perm_gpu_hook_inspect'),
  ('rp_gpu_hook_sync', 'builtin_role_admin', 'perm_gpu_hook_sync');
