-- 存储类名称候选沿用已有 PVC 列表权限，不授予读取存储类详情的权限。
INSERT INTO platform_permission (id,domain,service,resource,action,code,description)
VALUES ('perm_res_sc_options','API','platform-api','/storageclasses/options','POST','tenant:pvc:list','查询存储类名称候选')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission (id,role_id,permission_id)
SELECT REPLACE(UUID(),'-',''),role_id,'perm_res_sc_options'
FROM platform_role_permission WHERE permission_id='perm_res_pvc_list';

-- 只修改平台内置的租户模板，保留自定义模板及既有规则。执行后请在「RBAC 模板」中重下发全部模板。
-- 概览只列出本命名空间的配额。告警规则使用服务端应用，PostgreSQL 删除用户时更新 ensure 字段。
UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT(
    'apiGroups', JSON_ARRAY(''),
    'resources', JSON_ARRAY('resourcequotas'),
    'verbs', JSON_ARRAY('list')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1 AND deleted_at IS NULL
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT(
    'apiGroups', JSON_ARRAY(''),
    'resources', JSON_ARRAY('resourcequotas'),
    'verbs', JSON_ARRAY('list')), '$.rules');

UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT(
    'apiGroups', JSON_ARRAY('monitoring.coreos.com'),
    'resources', JSON_ARRAY('prometheusrules'),
    'verbs', JSON_ARRAY('get', 'list', 'create', 'patch', 'delete')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1 AND deleted_at IS NULL
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT(
    'apiGroups', JSON_ARRAY('monitoring.coreos.com'),
    'resources', JSON_ARRAY('prometheusrules'),
    'verbs', JSON_ARRAY('get', 'list', 'create', 'patch', 'delete')), '$.rules');

UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT(
    'apiGroups', JSON_ARRAY('kafka.strimzi.io'),
    'resources', JSON_ARRAY('kafkausers'),
    'verbs', JSON_ARRAY('create', 'patch', 'delete')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1 AND deleted_at IS NULL
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT(
    'apiGroups', JSON_ARRAY('kafka.strimzi.io'),
    'resources', JSON_ARRAY('kafkausers'),
    'verbs', JSON_ARRAY('create', 'patch', 'delete')), '$.rules');

UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT(
    'apiGroups', JSON_ARRAY('postgresql.cnpg.io'),
    'resources', JSON_ARRAY('databaseroles'),
    'verbs', JSON_ARRAY('get', 'list', 'create', 'patch', 'update')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1 AND deleted_at IS NULL
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT(
    'apiGroups', JSON_ARRAY('postgresql.cnpg.io'),
    'resources', JSON_ARRAY('databaseroles'),
    'verbs', JSON_ARRAY('get', 'list', 'create', 'patch', 'update')), '$.rules');
