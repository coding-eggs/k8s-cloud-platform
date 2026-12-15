-- 证书入口与签发权限。租户的签发范围由各命名空间的签发策略进一步限制。
INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_cluster_cert_page','Page','platform-api','/certificates','VIEW','platform:page:certificate.list','页面·集群证书'),
 ('perm_cluster_cert_list','API','platform-api','/cluster/certificates','POST','platform:cluster:manage','查询集群证书和签发配置'),
 ('perm_cluster_cert_usages','API','platform-api','/cluster/certificates/usages','POST','platform:cluster:manage','查看集群证书关联工作负载'),
 ('perm_cluster_cert_issue','API','platform-api','/cluster/certificates/issue','POST','platform:cluster:manage','申请集群证书'),
 ('perm_cluster_cert_update','API','platform-api','/cluster/certificates/update','POST','platform:cluster:manage','更新集群证书'),
 ('perm_cluster_cert_renew','API','platform-api','/cluster/certificates/renew','POST','platform:cluster:manage','续签集群证书'),
 ('perm_cluster_cert_delete','API','platform-api','/cluster/certificates/delete','POST','platform:cluster:manage','删除集群证书'),
 ('perm_cluster_cert_issuer','API','platform-api','/cluster/certificates/issuer','POST','platform:cluster:manage','创建证书签发者'),
 ('perm_cluster_cert_policy','API','platform-api','/cluster/certificates/policy','POST','platform:cluster:manage','设置命名空间证书签发策略'),
 ('perm_tenant_cert_page','Page','platform-api','/resources/certificates','VIEW','tenant:page:certificate.list','页面·租户证书'),
 ('perm_tenant_cert_list','API','platform-api','/certificates','POST','tenant:certificate:read','查看租户证书和可用签发策略'),
 ('perm_tenant_cert_usages','API','platform-api','/certificates/usages','POST','tenant:certificate:read','查看租户证书关联工作负载'),
 ('perm_cert_mount_options','API','platform-api','/certificates/mount-options','POST','tenant:secret:list','列出可挂载的 TLS 证书'),
 ('perm_tenant_cert_issue','API','platform-api','/certificates/issue','POST','tenant:certificate:manage','申请租户证书'),
 ('perm_tenant_cert_update','API','platform-api','/certificates/update','POST','tenant:certificate:manage','更新租户证书'),
 ('perm_tenant_cert_renew','API','platform-api','/certificates/renew','POST','tenant:certificate:manage','续签租户证书'),
 ('perm_tenant_cert_delete','API','platform-api','/certificates/delete','POST','tenant:certificate:manage','删除租户证书')
ON DUPLICATE KEY UPDATE code=VALUES(code),description=VALUES(description);

INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('rp_cert_',MD5(CONCAT(r.id,p.id))),r.id,p.id
FROM platform_role r CROSS JOIN platform_permission p
WHERE (r.id='builtin_role_admin' AND p.id IN ('perm_cluster_cert_page','perm_cluster_cert_list','perm_cluster_cert_usages',
       'perm_cluster_cert_issue','perm_cluster_cert_update','perm_cluster_cert_renew','perm_cluster_cert_delete',
       'perm_cluster_cert_issuer','perm_cluster_cert_policy'))
   OR (r.id='builtin_role_tenant_admin' AND p.id IN ('perm_tenant_cert_page','perm_tenant_cert_list','perm_tenant_cert_usages',
       'perm_tenant_cert_issue','perm_tenant_cert_update','perm_tenant_cert_renew','perm_tenant_cert_delete'));

-- 工作负载编辑器共用挂载候选，平台和租户均沿用原 Secret 列表权限。
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT DISTINCT CONCAT('rp_cert_',MD5(CONCAT(rp.role_id,'perm_cert_mount_options'))),rp.role_id,'perm_cert_mount_options'
FROM platform_role_permission rp
JOIN platform_permission src ON src.id=rp.permission_id
WHERE src.service='platform-api' AND src.domain='API' AND src.deleted_at IS NULL
  AND src.resource='/secrets/list' AND src.action='POST' AND src.code='tenant:secret:list';

-- 仅向已有 Secret 列表权限的租户角色补只读入口，不从 Secret 写权限推导签发权限。
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT DISTINCT CONCAT('rp_cert_',MD5(CONCAT(r.id,p.id))),r.id,p.id
FROM platform_role r
JOIN platform_role_permission rp ON rp.role_id=r.id
JOIN platform_permission src ON src.id=rp.permission_id
JOIN platform_permission p ON p.id IN ('perm_tenant_cert_page','perm_tenant_cert_list','perm_tenant_cert_usages')
WHERE r.scope='TENANT' AND r.deleted_at IS NULL AND src.deleted_at IS NULL
  AND src.service='platform-api' AND src.code='tenant:secret:list';
