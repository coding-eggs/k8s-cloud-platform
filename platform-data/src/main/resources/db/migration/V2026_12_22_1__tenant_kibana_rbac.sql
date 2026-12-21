-- ES 详情会读取同名 Kibana，启停时还需创建、应用配置或删除 Kibana。
-- 执行后在「RBAC 模板」中重下发全部模板，使集群中的 ClusterRole 生效。
UPDATE platform_rbac_template
SET rules = JSON_ARRAY_APPEND(rules, '$.rules', JSON_OBJECT(
    'apiGroups', JSON_ARRAY('kibana.k8s.elastic.co'),
    'resources', JSON_ARRAY('kibanas'),
    'verbs', JSON_ARRAY('get', 'create', 'patch', 'delete')))
WHERE id = 'builtin_tenant_ns_admin' AND built_in = 1 AND deleted_at IS NULL
  AND NOT JSON_CONTAINS(rules, JSON_OBJECT(
    'apiGroups', JSON_ARRAY('kibana.k8s.elastic.co'),
    'resources', JSON_ARRAY('kibanas'),
    'verbs', JSON_ARRAY('get', 'create', 'patch', 'delete')), '$.rules');
