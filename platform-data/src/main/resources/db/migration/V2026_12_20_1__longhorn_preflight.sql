-- Longhorn 预检会启动临时 Pod，仅授予平台管理员。组件操作继续使用现有接口和操作记录。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_cluster_lh_preflight', 'API', 'platform-api', '/cluster/components/longhorn/preflight', 'POST', 'platform:cluster:manage', '预检 Longhorn 节点和磁盘')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_cluster_lh_preflight', 'builtin_role_admin', 'perm_cluster_lh_preflight');
