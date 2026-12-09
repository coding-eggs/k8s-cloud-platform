CREATE TABLE platform_snapshot_plan (
  id varchar(32) PRIMARY KEY, allocation_id varchar(64) NOT NULL, owner_name varchar(128) NOT NULL,
  tenant_id varchar(64) NOT NULL, cluster_id varchar(64) NOT NULL, namespace varchar(63) NOT NULL,
  platform_scope boolean NOT NULL DEFAULT false,
  pvc_name varchar(253) NOT NULL, pvc_uid varchar(64) NOT NULL, class_name varchar(253) NOT NULL,
  local_time varchar(5) NOT NULL, zone_id varchar(64) NOT NULL, retain_count int NOT NULL,
  channel varchar(63), paused boolean NOT NULL DEFAULT false, next_at bigint NOT NULL, skip_before bigint NOT NULL DEFAULT 0,
  KEY idx_snapshot_due (paused,next_at), KEY idx_snapshot_scope (allocation_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE platform_snapshot_run (
  id varchar(32) PRIMARY KEY, kind varchar(12) NOT NULL, state varchar(12) NOT NULL,
  allocation_id varchar(64) NOT NULL, owner_name varchar(128) NOT NULL, plan_id varchar(32),
  namespace_uid varchar(64), platform_scope boolean NOT NULL DEFAULT false,
  snapshot_cursor varchar(128), pvc_cursor varchar(128), pod_cursor varchar(128),
  snapshot_name varchar(253) NOT NULL, snapshot_uid varchar(64), owner_token varchar(36) NOT NULL,
  storage_class_name varchar(253), access_mode varchar(32), size varchar(64),
  pvc_uid varchar(64), pod_uid varchar(64), due_at bigint NOT NULL, started_at bigint NOT NULL, finished_at bigint,
  message varchar(1024), cleanup_pending boolean NOT NULL DEFAULT false, retired boolean NOT NULL DEFAULT false,
  notice_state varchar(16), notice_error varchar(512),
  UNIQUE KEY uk_snapshot_tick (plan_id,due_at), KEY idx_snapshot_work (state,cleanup_pending),
  KEY idx_snapshot_verify (allocation_id,snapshot_uid,kind), KEY idx_snapshot_notice (notice_state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
 ('perm_snapshot_overview','API','platform-api','/snapshot-automation/overview','POST','tenant:volumesnapshot:read','快照计划和运行历史'),
 ('perm_snapshot_plan','API','platform-api','/snapshot-automation/plan','POST','tenant:volumesnapshot:plan','创建定时卷快照计划'),
 ('perm_snapshot_pause','API','platform-api','/snapshot-automation/pause','POST','tenant:volumesnapshot:plan','暂停或恢复快照计划'),
 ('perm_snapshot_verify','API','platform-api','/snapshot-automation/verify','POST','tenant:volumesnapshot:verify','验证快照恢复');

INSERT INTO platform_role_permission (id,role_id,permission_id)
SELECT CONCAT('rp_snap_',SUBSTRING(MD5(CONCAT(r.id,p.id)),1,24)), r.id, p.id
FROM platform_role r CROSS JOIN platform_permission p
WHERE p.id IN ('perm_snapshot_overview','perm_snapshot_plan','perm_snapshot_pause','perm_snapshot_verify')
 AND (r.id IN ('builtin_role_admin','builtin_role_tenant_admin')
      OR (r.id='builtin_role_tenant_member' AND p.id='perm_snapshot_overview'));
