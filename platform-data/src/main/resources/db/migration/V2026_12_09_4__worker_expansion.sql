CREATE TABLE platform_worker_expansion (
  job_id varchar(36) NOT NULL PRIMARY KEY,
  cluster_id varchar(64) NOT NULL,
  cluster_uid varchar(64) NOT NULL,
  baseline_uids mediumtext NOT NULL,
  started_at bigint NOT NULL,
  deadline bigint NOT NULL,
  checked_at bigint NOT NULL,
  error varchar(500) DEFAULT NULL,
  KEY ix_worker_cluster (cluster_id, started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE platform_worker_registration (
  job_id varchar(36) NOT NULL,
  cluster_uid varchar(64) NOT NULL,
  name varchar(253) NOT NULL,
  ip varchar(15) NOT NULL,
  ssh_user varchar(64) NOT NULL,
  ssh_port int NOT NULL,
  phase varchar(16) NOT NULL,
  node_uid varchar(64) DEFAULT NULL,
  claimed_name varchar(253) GENERATED ALWAYS AS (IF(phase IN ('READY','CANCELLED'),NULL,name)) STORED,
  claimed_ip varchar(15) GENERATED ALWAYS AS (IF(phase IN ('READY','CANCELLED'),NULL,ip)) STORED,
  PRIMARY KEY (job_id,name),
  UNIQUE KEY uk_worker_name (cluster_uid,claimed_name),
  UNIQUE KEY uk_worker_ip (cluster_uid,claimed_ip),
  UNIQUE KEY uk_worker_uid (cluster_uid,node_uid),
  KEY ix_worker_phase (phase,job_id),
  FOREIGN KEY (job_id) REFERENCES platform_worker_expansion(job_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO platform_permission (id,domain,service,resource,action,code,description) VALUES
  ('perm_worker_create','API','platform-api','/nodes/expansion/create','POST','platform:cluster:manage','登记工作节点扩容'),
  ('perm_worker_list','API','platform-api','/nodes/expansion/list','GET','platform:cluster:manage','查看工作节点扩容'),
  ('perm_worker_recheck','API','platform-api','/nodes/expansion/recheck','POST','platform:cluster:manage','重新检查工作节点'),
  ('perm_worker_cancel','API','platform-api','/nodes/expansion/cancel','POST','platform:cluster:manage','结束工作节点跟踪');
INSERT INTO platform_role_permission (id,role_id,permission_id) VALUES
  ('rp_admin_worker_create','builtin_role_admin','perm_worker_create'),
  ('rp_admin_worker_list','builtin_role_admin','perm_worker_list'),
  ('rp_admin_worker_recheck','builtin_role_admin','perm_worker_recheck'),
  ('rp_admin_worker_cancel','builtin_role_admin','perm_worker_cancel');
