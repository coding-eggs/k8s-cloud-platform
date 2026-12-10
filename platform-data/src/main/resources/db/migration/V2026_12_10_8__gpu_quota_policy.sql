CREATE TABLE IF NOT EXISTS platform_gpu_quota_policy (
  cluster_id varchar(64) NOT NULL,
  namespace_name varchar(63) NOT NULL,
  namespace_uid varchar(64) NOT NULL,
  revision bigint NOT NULL DEFAULT 0,
  desired_json mediumtext NOT NULL,
  status varchar(16) NOT NULL,
  message text,
  PRIMARY KEY (cluster_id,namespace_name),
  KEY idx_gpu_quota_pending (status,cluster_id,namespace_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_gpu_quota_list','API','platform-api','/cluster/gpu-quotas','POST','platform:cluster:manage','查看命名空间 GPU 分规格额度'),
 ('perm_gpu_quota_apply','API','platform-api','/cluster/gpu-quotas/apply','POST','platform:cluster:manage','配置命名空间 GPU 分规格额度'),
 ('perm_gpu_quota_enable','API','platform-api','/cluster/gpu-quotas/enable-admission','POST','platform:cluster:manage','启用集群 GPU 配额准入')
ON DUPLICATE KEY UPDATE code=VALUES(code);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('builtin_gpu_quota_list','builtin_role_admin','perm_gpu_quota_list'),
 ('builtin_gpu_quota_apply','builtin_role_admin','perm_gpu_quota_apply'),
 ('builtin_gpu_quota_enable','builtin_role_admin','perm_gpu_quota_enable');
