INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_gpu_quota_disable','API','platform-api','/cluster/gpu-quotas/disable-admission','POST','platform:cluster:manage','停用命名空间 GPU 准入')
ON DUPLICATE KEY UPDATE code=VALUES(code);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('builtin_gpu_quota_disable','builtin_role_admin','perm_gpu_quota_disable');
