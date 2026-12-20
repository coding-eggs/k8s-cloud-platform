-- 集群管理员检查并手动清理无依赖的 GPU DeviceClass
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_gpu_dc_check','API','platform-api','/nodes/gpu-device-class/check','POST','platform:cluster:manage','检查整卡 DeviceClass 清理依赖'),
 ('perm_gpu_dc_delete','API','platform-api','/nodes/gpu-device-class/delete','POST','platform:cluster:manage','删除无依赖的整卡 DeviceClass')
ON DUPLICATE KEY UPDATE code=VALUES(code);
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('builtin_gpu_dc_check','builtin_role_admin','perm_gpu_dc_check'),
 ('builtin_gpu_dc_delete','builtin_role_admin','perm_gpu_dc_delete');
