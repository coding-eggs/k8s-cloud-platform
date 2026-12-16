-- 已接入和新接入的集群均默认禁止租户配置控制面调度。
ALTER TABLE `k8s_cluster`
    ADD COLUMN `allow_tenant_control_plane_scheduling` tinyint(1) NOT NULL DEFAULT 0 COMMENT '是否允许租户配置控制面调度，默认关闭';
