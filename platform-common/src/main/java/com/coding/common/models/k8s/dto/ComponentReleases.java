package com.coding.common.models.k8s.dto;

/** API 卸载计划与执行面共用的固定发布。分两次安装的发布也只声明一个目标。 */
public final class ComponentReleases {
    public static final ComponentUninstallTarget CERT_MANAGER = new ComponentUninstallTarget(
            "cert-manager", "platform-cert-manager", "cert-manager", "v1.21.2");

    public static final ComponentUninstallTarget TEKTON = new ComponentUninstallTarget(
            "tekton-operator", "platform-tekton-operator", "tekton-operator", "0.81.2");

    public static final ComponentUninstallTarget NFS_CSI = new ComponentUninstallTarget(
            "kube-system", "platform-csi-driver-nfs", "csi-driver-nfs", "4.13.6");
    public static final String NFS_DRIVER = "nfs.csi.k8s.io";
    public static final String NFS_STORAGE_CLASS = "nfs-csi";

    public static final ComponentUninstallTarget OTEL = new ComponentUninstallTarget(
            "opentelemetry-operator-system", "platform-otel-operator", "otel-operator", "0.126.0");

    public static final ComponentUninstallTarget PROMETHEUS = new ComponentUninstallTarget(
            "monitor", "platform-kps", "prometheus-operator", "92.10.1");

    private ComponentReleases() {
    }
}
