-- 存量环境先运行 scripts/backfill_namespace_uids.py 核实历史分配，确认并补齐 UID 后再迁移应用。
-- 发布前执行。历史应用仅绑定到创建时已存在、当前仍有效且有 UID 的同租户分配。
ALTER TABLE platform_application
  ADD COLUMN allocation_id varchar(64) NULL,
  ADD COLUMN namespace_uid varchar(64) NULL;

UPDATE platform_application a
JOIN platform_tenant_namespace n ON n.tenant_id=a.tenant_id AND n.cluster_id=a.cluster_id
  AND n.namespace=a.namespace AND n.lifecycle='ACTIVE'
  AND (n.expires_at IS NULL OR n.expires_at > UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)
  AND n.namespace_uid IS NOT NULL AND n.namespace_uid<>'' AND n.create_time<=a.created_at
SET a.allocation_id=n.id, a.namespace_uid=n.namespace_uid
WHERE a.deleted_at IS NULL AND a.allocation_id IS NULL;

-- 核对这些历史应用的原始归属。未核实前禁止发布和清理，不能按同名空间自动认领。
SELECT id,tenant_id,cluster_id,namespace FROM platform_application
WHERE deleted_at IS NULL AND (allocation_id IS NULL OR namespace_uid IS NULL);
