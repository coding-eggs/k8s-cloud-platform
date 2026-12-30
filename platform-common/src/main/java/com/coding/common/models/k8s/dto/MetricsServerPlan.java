package com.coding.common.models.k8s.dto;

/** 安装配方和执行面共用的 metrics-server 固定发布。组件编码、Chart 和工作负载名称一致。 */
public final class MetricsServerPlan {
    public static final String NAME = "metrics-server";
    public static final String NS = "kube-system";
    public static final String RELEASE = "platform-metrics-server";
    public static final String VERSION = "3.14.0";
    public static final ComponentUninstallTarget UNINSTALL_TARGET =
            new ComponentUninstallTarget(NS, RELEASE, NAME, VERSION);

    private MetricsServerPlan() {
    }
}
