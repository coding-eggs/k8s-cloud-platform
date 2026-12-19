-- Pod 详情按名称查询本命名空间的 DRA 申领。只更新内置模板，执行后在 RBAC 模板页重新下发。
UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules',
    JSON_OBJECT('apiGroups', JSON_ARRAY('resource.k8s.io'), 'resources', JSON_ARRAY('resourceclaims'), 'verbs', JSON_ARRAY('get')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1
  AND NOT JSON_CONTAINS(rules,
    JSON_OBJECT('apiGroups', JSON_ARRAY('resource.k8s.io'), 'resources', JSON_ARRAY('resourceclaims'), 'verbs', JSON_ARRAY('get')),
    '$.rules');
