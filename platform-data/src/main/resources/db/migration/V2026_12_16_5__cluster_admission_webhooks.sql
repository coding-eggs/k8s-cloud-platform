-- 集群详情中的准入控制，只读。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_cluster_admission_hooks', 'API', 'platform-api', '/cluster/admission-webhooks', 'POST', 'platform:cluster:manage', '查看集群准入 Webhook 及后端诊断')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_cluster_admission_hooks', 'builtin_role_admin', 'perm_cluster_admission_hooks');
