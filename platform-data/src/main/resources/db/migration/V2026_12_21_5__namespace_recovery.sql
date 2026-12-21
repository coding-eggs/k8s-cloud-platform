-- 在应用分配身份迁移和存量 UID 核对完成后执行。迁移期间暂停分配、发布及回收。
ALTER TABLE platform_tenant_namespace ADD COLUMN lifecycle_attempt_at bigint NULL;
ALTER TABLE platform_middleware_instance ADD COLUMN allocation_id varchar(64) NULL;
ALTER TABLE platform_pipeline ADD COLUMN allocation_id varchar(64) NULL;
ALTER TABLE platform_pipeline_run ADD COLUMN namespace_retired boolean NOT NULL DEFAULT false;

UPDATE platform_middleware_instance m JOIN platform_tenant_namespace n
  ON n.cluster_id=m.cluster_id AND n.namespace=m.namespace AND n.tenant_id=m.tenant_id
SET m.allocation_id=n.id
WHERE m.deleted_at IS NULL AND m.allocation_id IS NULL AND n.create_time<=m.created_at
  AND n.namespace_uid IS NOT NULL AND n.namespace_uid<>'';

-- 流水线本身无租户字段。只绑定有相同租户执行记录且无冲突的历史流水线。
UPDATE platform_pipeline p JOIN platform_tenant_namespace n
  ON n.cluster_id=p.cluster_id AND n.namespace=p.namespace
SET p.allocation_id=n.id
WHERE p.allocation_id IS NULL AND n.create_time<=p.created_at AND n.namespace_uid IS NOT NULL AND n.namespace_uid<>''
  AND EXISTS (SELECT 1 FROM platform_pipeline_run r WHERE r.pipeline_id=p.id AND r.tenant_id=n.tenant_id)
  AND NOT EXISTS (SELECT 1 FROM platform_pipeline_run r WHERE r.pipeline_id=p.id AND r.tenant_id<>n.tenant_id);

-- 未绑定的历史记录须人工核实，回收不会仅凭名称认领。
SELECT id,cluster_id,namespace FROM platform_pipeline WHERE allocation_id IS NULL;
SELECT id,cluster_id,namespace FROM platform_middleware_instance WHERE allocation_id IS NULL AND deleted_at IS NULL;

INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
  ('perm_ns_recovery_retry','API','platform-api','/namespace-requests/retry','POST','platform:namespace:reclaim','重试原回收任务'),
  ('perm_alloc_preview','API','platform-api','/tenant/namespace/allocation-preview','POST','platform:allocation:manage','检查已有空间归属'),
  ('perm_alloc_retry','API','platform-api','/tenant/namespace/retry','POST','platform:allocation:manage','重试手动分配')
ON DUPLICATE KEY UPDATE code=VALUES(code);
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id)
SELECT CONCAT('nr_',MD5(CONCAT(rp.role_id,p.id))),rp.role_id,p.id
FROM platform_role_permission rp JOIN platform_permission p
  ON (rp.permission_id='perm_ns_req_preview' AND p.id='perm_ns_recovery_retry')
  OR (rp.permission_id='perm_alloc_manage' AND p.id IN ('perm_alloc_preview','perm_alloc_retry'));
