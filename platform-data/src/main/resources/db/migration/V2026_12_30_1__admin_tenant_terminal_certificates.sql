-- 平台管理员切入租户后，沿用租户终端和证书入口的空间校验与签发策略。
-- 仅绑定已有权限，依赖 V2026_12_15_1 和 V2026_12_21_1 的权限数据。
INSERT IGNORE INTO platform_role_permission (id,role_id,permission_id)
SELECT CONCAT('rp_admin_',p.id),r.id,p.id
FROM platform_role r CROSS JOIN platform_permission p
WHERE r.id='builtin_role_admin' AND r.code='admin' AND r.scope='PLATFORM' AND r.built_in=1 AND r.deleted_at IS NULL
  AND p.service='platform-api' AND p.deleted_at IS NULL
  AND (
       (p.id='perm_tenant_pod_exec' AND p.code='tenant:pod:exec')
    OR (p.id='perm_tenant_cert_page' AND p.code='tenant:page:certificate.list')
    OR (p.id IN ('perm_tenant_cert_list','perm_tenant_cert_usages') AND p.code='tenant:certificate:read')
    OR (p.id IN ('perm_tenant_cert_issue','perm_tenant_cert_update','perm_tenant_cert_renew','perm_tenant_cert_delete')
        AND p.code='tenant:certificate:manage')
  );
