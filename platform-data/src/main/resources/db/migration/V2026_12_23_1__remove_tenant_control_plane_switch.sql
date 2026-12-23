-- 仅旧库执行。所有读取旧列的 platform-api 和 k8s-server 副本下线后再执行。
ALTER TABLE `k8s_cluster` DROP COLUMN `allow_tenant_control_plane_scheduling`;
