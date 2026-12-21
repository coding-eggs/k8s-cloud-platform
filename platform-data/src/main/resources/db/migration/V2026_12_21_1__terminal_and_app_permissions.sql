-- 网关及 API 在部署新版本前需要同时看到两条 GET 权限。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_tenant_pod_exec','API','platform-api','/ws/pod/exec','GET','tenant:pod:exec','进入本租户容器终端及下载文件'),
 ('perm_platform_pod_exec','API','platform-api','/ws/cluster/pod/exec','GET','platform:pod:exec','平台管理员跨命名空间进入容器终端')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('rp_tenant_admin_pod_exec','builtin_role_tenant_admin','perm_tenant_pod_exec'),
 ('rp_admin_pod_exec','builtin_role_admin','perm_platform_pod_exec');

-- 只更新内置模板。升级后重新同步集群上的模板 ClusterRole。
UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT('apiGroups', JSON_ARRAY('autoscaling'),
    'resources', JSON_ARRAY('horizontalpodautoscalers'),
    'verbs', JSON_ARRAY('get','list','watch','create','patch','update','delete')))
WHERE id='builtin_tenant_ns_admin' AND built_in=1
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT('apiGroups', JSON_ARRAY('autoscaling'),
    'resources', JSON_ARRAY('horizontalpodautoscalers')), '$.rules');
