ALTER TABLE k8s_cluster
    ADD COLUMN connection_revision BIGINT NOT NULL DEFAULT 1 COMMENT '集群连接配置版本';
