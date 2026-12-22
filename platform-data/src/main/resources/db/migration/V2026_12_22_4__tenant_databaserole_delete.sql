-- CNPG 通过删除 DatabaseRole 回收数据库账号。执行后在平台「RBAC 模板」中重下发全部模板。
-- 仅向内置租户模板补充单个角色的删除权限，保留既有规则和自定义模板。
UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT(
    'apiGroups', JSON_ARRAY('postgresql.cnpg.io'),
    'resources', JSON_ARRAY('databaseroles'),
    'verbs', JSON_ARRAY('delete')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1 AND deleted_at IS NULL
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT(
    'apiGroups', JSON_ARRAY('postgresql.cnpg.io'),
    'resources', JSON_ARRAY('databaseroles'),
    'verbs', JSON_ARRAY('delete')), '$.rules');
