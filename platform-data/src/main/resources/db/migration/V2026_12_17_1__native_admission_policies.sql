-- 原生准入策略和绑定，预检和写入另需平台管理员角色。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_cluster_policy_list', 'API', 'platform-api', '/cluster/admission-policies', 'POST', 'platform:cluster:manage', '查看原生准入策略和绑定'),
  ('perm_cluster_policy_preview', 'API', 'platform-api', '/cluster/admission-policies/preview', 'POST', 'platform:cluster:policy:manage', '预检原生准入策略和绑定'),
  ('perm_cluster_policy_change', 'API', 'platform-api', '/cluster/admission-policies/change', 'POST', 'platform:cluster:policy:manage', '维护原生准入策略和绑定')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_cluster_policy_list', 'builtin_role_admin', 'perm_cluster_policy_list'),
  ('rp_cluster_policy_preview', 'builtin_role_admin', 'perm_cluster_policy_preview'),
  ('rp_cluster_policy_change', 'builtin_role_admin', 'perm_cluster_policy_change');
