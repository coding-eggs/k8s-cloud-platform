-- 集群详情中的 CRD 只读查询，限平台集群管理权限。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_cluster_crd_list', 'API', 'platform-api', '/cluster/crds', 'POST', 'platform:cluster:manage', '列出集群 CRD 和转换 Webhook 状态'),
  ('perm_cluster_crd_instances', 'API', 'platform-api', '/cluster/crds/instances', 'POST', 'platform:cluster:manage', '分页查看自定义资源实例'),
  ('perm_cluster_crd_yaml', 'API', 'platform-api', '/cluster/crds/yaml', 'POST', 'platform:cluster:manage', '查看 CRD 或实例的脱敏 YAML')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
  ('rp_cluster_crd_list', 'builtin_role_admin', 'perm_cluster_crd_list'),
  ('rp_cluster_crd_instances', 'builtin_role_admin', 'perm_cluster_crd_instances'),
  ('rp_cluster_crd_yaml', 'builtin_role_admin', 'perm_cluster_crd_yaml');
