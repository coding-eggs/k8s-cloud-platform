ALTER TABLE k8s_cluster ADD COLUMN probed_versions JSON NULL COMMENT '集群版本与运行时逐项探测快照';
