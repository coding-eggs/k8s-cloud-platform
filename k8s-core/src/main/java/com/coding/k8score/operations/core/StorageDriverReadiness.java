package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.ReplicaAvailability;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 同一批存储类共享探测结果。仅按驱动检查平台管理的组件，外部 CSI 有自己的部署拓扑。 */
public final class StorageDriverReadiness {
    private final KubernetesClient client;
    private final Set<String> registered;
    private final Map<String, ControllerStatus> deployments = new HashMap<>();

    /**
     * 区分控制器不可用与可继续运行但需要提示的状态。
     *
     * @param unavailableReason 控制器不可用的原因
     * @param warning 就绪检查警告
     */
    private record ControllerStatus(String unavailableReason, String warning) {}

    public StorageDriverReadiness(KubernetesClient client, Set<String> registered) {
        this.client = client;
        this.registered = registered;
    }

    /** 检查存储驱动及其控制器的就绪情况。 */
    public void inspect(StorageClassDTO row) {
        String driver = row.getProvisioner();
        boolean nfs = "nfs.csi.k8s.io".equals(driver);
        if (!nfs && !"driver.longhorn.io".equals(driver)) {
            return;
        }
        String name = nfs ? "NFS CSI" : "Longhorn";
        if (!registered.contains(driver)) {
            row.setUnavailableReason("未探测到 " + name + " 驱动注册，请检查组件安装和运行状态");
            return;
        }
        String namespace = nfs ? "kube-system" : "longhorn-system";
        ControllerStatus provisioner =
                controller(namespace, nfs ? "csi-nfs-controller" : "csi-provisioner", name + " 卷供应控制器");
        row.setUnavailableReason(provisioner.unavailableReason());
        row.setWarning(provisioner.warning());
        if (provisioner.unavailableReason() != null) {
            return;
        }

        // NFS 的快照控制器随驱动安装。Longhorn 的快照插件独立部署，不要求安装 NFS。
        ControllerStatus snapshot =
                controller(namespace, nfs ? "snapshot-controller" : "csi-snapshotter", name + " 快照控制器");
        row.setSnapshotUnavailableReason(snapshot.unavailableReason());
        row.setSnapshotWarning(snapshot.warning());
    }

    /** 检查存储控制器是否可用并收集异常提示。 */
    private ControllerStatus controller(String namespace, String name, String label) {
        return deployments.computeIfAbsent(namespace + "/" + name, key -> {
            ControllerStatus unknown = new ControllerStatus("暂时无法获取 " + label + "状态，请重新探测", null);
            ControllerStatus offline = new ControllerStatus(label + "未就绪，请检查集群组件", null);
            try {
                Deployment d = client.apps().deployments().inNamespace(namespace).withName(name).get();
                if (d == null || (d.getMetadata() != null && d.getMetadata().getDeletionTimestamp() != null)) {
                    return offline;
                }
                if (d.getSpec() == null || d.getStatus() == null) {
                    return unknown;
                }
                Integer desired = d.getSpec().getReplicas();
                Integer available = d.getStatus().getAvailableReplicas();
                if (desired == null || available == null) {
                    return unknown;
                }
                if (!ReplicaAvailability.serving(available, desired)) {
                    return offline;
                }
                // 滚动更新期间只要还有可用副本就能提供服务；缩到 0 时不能依赖残留副本。
                return new ControllerStatus(null, ReplicaAvailability.partialWarning(label, available, desired, false));
            } catch (RuntimeException e) {
                return unknown;
            }
        });
    }

    /** 定时任务实际创建前再读集群，清理与轮询不经过这里。 */
    public static void requireSnapshotDriver(KubernetesClient client, String storageClassName, String snapshotDriver) {
        if (storageClassName == null || storageClassName.isBlank()) {
            throw new IllegalStateException("无法确认快照所用的存储类");
        }
        StorageClass sc = client.storage().v1().storageClasses().withName(storageClassName).get();
        if (sc == null) {
            throw new IllegalStateException("未找到存储类 " + storageClassName);
        }
        if (snapshotDriver == null || snapshotDriver.isBlank() || !snapshotDriver.equals(sc.getProvisioner())) {
            throw new IllegalStateException("存储类 " + storageClassName + " 与快照驱动不匹配，请检查快照类配置");
        }
        if (!"nfs.csi.k8s.io".equals(snapshotDriver) && !"driver.longhorn.io".equals(snapshotDriver)) {
            return;
        }
        StorageClassDTO row = new StorageClassDTO();
        row.setProvisioner(sc.getProvisioner());
        new StorageDriverReadiness(client, CoreV1StorageClassOperations.csiDriverNames(client)).inspect(row);
        if (row.getUnavailableReason() != null) {
            throw new IllegalStateException(row.getUnavailableReason());
        }
        if (row.getSnapshotUnavailableReason() != null) {
            throw new IllegalStateException(row.getSnapshotUnavailableReason());
        }
    }
}
