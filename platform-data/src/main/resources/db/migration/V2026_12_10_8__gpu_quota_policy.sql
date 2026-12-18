INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_gpu_quota_list','API','platform-api','/cluster/gpu-quotas','POST','platform:cluster:manage','查看命名空间 GPU 分规格额度'),
 ('perm_gpu_quota_apply','API','platform-api','/cluster/gpu-quotas/apply','POST','platform:cluster:manage','配置命名空间 GPU 分规格额度')
ON DUPLICATE KEY UPDATE code=VALUES(code);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('builtin_gpu_quota_list','builtin_role_admin','perm_gpu_quota_list'),
 ('builtin_gpu_quota_apply','builtin_role_admin','perm_gpu_quota_apply');
