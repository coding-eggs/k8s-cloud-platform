CREATE TABLE IF NOT EXISTS platform_gpu_quota_scope (
  cluster_id varchar(64) NOT NULL,
  namespace_name varchar(63) NOT NULL,
  namespace_uid varchar(64) NOT NULL,
  rules_json mediumtext NOT NULL,
  PRIMARY KEY (cluster_id,namespace_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS platform_gpu_pod_claim (
  cluster_id varchar(64) NOT NULL,
  namespace_name varchar(63) NOT NULL,
  pod_uid varchar(64) NOT NULL,
  request_uid varchar(64),
  pod_name varchar(253) NOT NULL,
  amounts_json mediumtext NOT NULL,
  reserved_at timestamp(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  observed boolean NOT NULL DEFAULT false,
  PRIMARY KEY (cluster_id,namespace_name,pod_uid),
  UNIQUE KEY uk_gpu_quota_request (cluster_id,namespace_name,request_uid),
  CONSTRAINT fk_gpu_quota_scope FOREIGN KEY (cluster_id,namespace_name)
    REFERENCES platform_gpu_quota_scope (cluster_id,namespace_name) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
