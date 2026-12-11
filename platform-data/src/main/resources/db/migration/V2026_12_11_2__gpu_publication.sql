INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_wl_gpu_options','API','platform-api','/workloads/gpu-options','POST','tenant:gpu:preview','读取命名空间获批 GPU 规格'),
 ('perm_wl_gpu_preview','API','platform-api','/workloads/gpu-preview','POST','tenant:gpu:preview','按规格预览 GPU 调度'),
 ('perm_wl_diagnostics','API','platform-api','/workloads/{name}/diagnostics','GET','tenant:workload:get','读取工作负载及子对象事件'),
 ('perm_pod_diagnostics','API','platform-api','/pods/{name}/diagnostics','GET','tenant:pod:get','读取当前 Pod 事件')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT DISTINCT CONCAT('rg_',MD5(CONCAT(rp.role_id,dest.id))),rp.role_id,dest.id
FROM platform_role_permission rp
JOIN platform_permission src ON src.id=rp.permission_id
JOIN platform_permission dest ON dest.service=src.service AND (
    (src.id='perm_res_wl_get' AND dest.id='perm_wl_diagnostics')
 OR (src.id='perm_res_pod_get' AND dest.id='perm_pod_diagnostics')
 OR (src.code IN ('tenant:workload:create','tenant:workload:update','tenant:application:write')
     AND dest.id IN ('perm_wl_gpu_options','perm_wl_gpu_preview')))
WHERE src.service='platform-api';
