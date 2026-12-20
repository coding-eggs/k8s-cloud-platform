-- 整卡规格目录的 DeviceClass 只读详情和缺失补建，沿用集群管理权限。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_gpu_dc_detail','API','platform-api','/nodes/gpu-device-class/detail','POST','platform:cluster:manage','查看整卡 DeviceClass 详情和 YAML'),
 ('perm_gpu_dc_repair','API','platform-api','/nodes/gpu-device-class/repair','POST','platform:cluster:manage','补建缺失的整卡 DeviceClass')
ON DUPLICATE KEY UPDATE code=VALUES(code);
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('builtin_gpu_dc_detail','builtin_role_admin','perm_gpu_dc_detail'),
 ('builtin_gpu_dc_repair','builtin_role_admin','perm_gpu_dc_repair');
