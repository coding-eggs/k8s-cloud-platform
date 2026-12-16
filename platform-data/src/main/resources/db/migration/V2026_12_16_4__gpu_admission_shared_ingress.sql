CREATE TABLE `platform_gpu_admission_member` (
  `target_id` varchar(64) NOT NULL COMMENT '启用托管准入的目标集群',
  `ingress_id` bigint NOT NULL COMMENT '管理集群 k8s-server 的应用 HTTPS 端口行',
  `management_id` varchar(64) NOT NULL,
  `namespace` varchar(63) NOT NULL,
  `app_id` varchar(64) NOT NULL,
  `service_key` varchar(64) NOT NULL,
  `backend_service` varchar(128) NOT NULL,
  `node_port` int NOT NULL COMMENT '最近一次关联的应用 HTTPS 端口',
  `sync_state` varchar(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / MISSING / PENDING',
  `source_ips` text NOT NULL COMMENT '最近一次成功发现的控制面 IP，逗号分隔',
  PRIMARY KEY (`target_id`),
  KEY `idx_gpu_admission_ingress` (`ingress_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='GPU 准入共享应用 HTTPS 入口成员';
