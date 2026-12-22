package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.StorageClassDTO;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 同一批存储类共享探测结果。仅按驱动检查平台管理的组件，外部 CSI 有自己的部署拓扑。 */
public final class StorageDriverReadiness {
    private final KubernetesClient client;
    private final Set<String> registered;
    private final Map<String, Boolean> deployments = new HashMap<>();

    public StorageDriverReadiness(KubernetesClient client, Set<String> registered) {
        this.client = client;
        this.registered = registered;
    }

    public void inspect(StorageClassDTO row) {
        String driver = row.getProvisioner();
        boolean nfs = "nfs.csi.k8s.io".equals(driver);
        if (!nfs && !"driver.longhorn.io".equals(driver)) return;
        String name = nfs ? "NFS CSI" : "Longhorn";
        if (!registered.contains(driver)) {
            row.setUnavailableReason("未探测到 " + name + " 驱动注册，请检查组件安装和运行状态");
            return;
        }
        try {
            if (!(nfs ? ready("kube-system", "csi-nfs-controller") : ready("longhorn-system", "csi-provisioner"))) {
                row.setUnavailableReason(name + " 卷供应控制器未就绪，请检查集群组件");
                return;
            }
        } catch (RuntimeException e) {
            row.setUnavailableReason("暂时无法获取 " + name + " 卷供应控制器状态，请重新探测");
            return;
        }
        // NFS 的快照控制器随驱动安装。Longhorn 的快照插件独立部署，不要求安装 NFS。
        try {
            if (!(nfs ? ready("kube-system", "snapshot-controller") : ready("longhorn-system", "csi-snapshotter"))) {
                row.setSnapshotUnavailableReason(name + " 快照控制器未就绪，请检查集群组件");
            }
        } catch (RuntimeException e) {
            row.setSnapshotUnavailableReason("暂时无法获取 " + name + " 快照控制器状态，请重新探测");
        }
    }

    private boolean ready(String namespace, String name) {
        return deployments.computeIfAbsent(namespace + "/" + name, key -> {
            var d = client.apps().deployments().inNamespace(namespace).withName(name).get();
            if (d == null || d.getStatus() == null || d.getSpec() == null
                    || (d.getMetadata() != null && d.getMetadata().getDeletionTimestamp() != null)) return false;
            Integer desired = d.getSpec().getReplicas();
            Integer available = d.getStatus().getAvailableReplicas();
            return desired != null && desired > 0 && available != null && available >= desired;
        });
    }

    /** 定时任务实际创建前再读集群，清理与轮询不经过这里。 */
    public static void requireSnapshotDriver(KubernetesClient client, String storageClassName, String snapshotDriver) {
        if (storageClassName == null || storageClassName.isBlank()) throw new IllegalStateException("无法确认快照所用的存储类");
        var sc = client.storage().v1().storageClasses().withName(storageClassName).get();
        if (sc == null) throw new IllegalStateException("未找到存储类 " + storageClassName);
        if (snapshotDriver == null || snapshotDriver.isBlank() || !snapshotDriver.equals(sc.getProvisioner())) {
            throw new IllegalStateException("存储类 " + storageClassName + " 与快照驱动不匹配，请检查快照类配置");
        }
        if (!"nfs.csi.k8s.io".equals(snapshotDriver) && !"driver.longhorn.io".equals(snapshotDriver)) return;
        var row = new StorageClassDTO();
        row.setProvisioner(sc.getProvisioner());
        new StorageDriverReadiness(client, CoreV1StorageClassOperations.csiDriverNames(client)).inspect(row);
        if (row.getUnavailableReason() != null) throw new IllegalStateException(row.getUnavailableReason());
        if (row.getSnapshotUnavailableReason() != null) throw new IllegalStateException(row.getSnapshotUnavailableReason());
    }
}
