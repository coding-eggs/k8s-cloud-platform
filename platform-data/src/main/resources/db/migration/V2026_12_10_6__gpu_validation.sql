CREATE TABLE IF NOT EXISTS platform_gpu_validation_run (
  id varchar(36) NOT NULL PRIMARY KEY,
  cluster_id varchar(64) NOT NULL,
  group_key varchar(128) NOT NULL,
  attempt int NOT NULL,
  status varchar(16) NOT NULL,
  created_at bigint NOT NULL,
  finished_at bigint DEFAULT NULL,
  representative varchar(253) DEFAULT NULL,
  job_uid varchar(64) DEFAULT NULL,
  request_json mediumtext,
  group_json mediumtext NOT NULL,
  evidence_json mediumtext,
  log_text mediumtext,
  message varchar(1000),
  cleanup_pending boolean NOT NULL DEFAULT false,
  recovery_message varchar(1000),
  race_retries int NOT NULL DEFAULT 0,
  UNIQUE KEY uk_gpu_attempt (cluster_id,group_key,attempt),
  KEY idx_gpu_work (cluster_id,status,cleanup_pending)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO platform_permission(id,domain,service,resource,action,code,description) VALUES
 ('perm_gpu_val_list','API','platform-api','/cluster/gpu-validations','POST','platform:cluster:manage','查看当前 GPU 节点池计算验收'),
 ('perm_gpu_val_retest','API','platform-api','/cluster/gpu-validations/retest','POST','platform:cluster:manage','重新验证当前 GPU 节点池配置'),
 ('perm_gpu_val_log','API','platform-api','/cluster/gpu-validations/log','POST','platform:cluster:manage','读取集群 GPU 验收日志')
ON DUPLICATE KEY UPDATE code=VALUES(code);
INSERT IGNORE INTO platform_role_permission(id,role_id,permission_id) VALUES
 ('builtin_gpu_val_list','builtin_role_admin','perm_gpu_val_list'),
 ('builtin_gpu_val_retest','builtin_role_admin','perm_gpu_val_retest'),
 ('builtin_gpu_val_log','builtin_role_admin','perm_gpu_val_log');
