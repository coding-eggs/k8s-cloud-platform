package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8sserver.components.install.UninstallWorkloads.Workload;
import tools.jackson.databind.JsonNode;

import java.util.Set;

import static com.coding.common.models.k8s.dto.ComponentReleases.NFS_DRIVER;
import static com.coding.common.models.k8s.dto.ComponentReleases.NFS_STORAGE_CLASS;
import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;

/** 卸载 NFS 驱动还会移除快照控制器，检查覆盖其他驱动的快照及尚未生成 PVC 的模板。 */
final class CsiNfsUninstall {
    private static final String NS = "kube-system";
    private static final String STORAGE = "storage.k8s.io/v1";
    private static final String SNAPSHOT = "nfs-csi-snapclass";
    private static final String SNAPSHOT_SUFFIX = ".snapshot.storage.k8s.io";
    private static final Set<String> DEFINITIONS = Set.of("volumesnapshots" + SNAPSHOT_SUFFIX,
            "volumesnapshotclasses" + SNAPSHOT_SUFFIX, "volumesnapshotcontents" + SNAPSHOT_SUFFIX);
    private static final Set<String> ROLES = Set.of("nfs-external-provisioner-role", "nfs-external-resizer-role",
            "snapshot-controller-runner");
    private static final Set<String> BINDINGS = Set.of("nfs-csi-resizer-role", "nfs-csi-provisioner-binding",
            "snapshot-controller-role");

    private CsiNfsUninstall() {
    }

    static void check(UninstallResources resources) {
        // 驱动、类、控制器和共享快照定义必须由同一次平台发布管理。
        resources.verify(DEFINITIONS, CsiNfsUninstall::allowed);
        resources.require("Deployment", NS, "csi-nfs-controller");
        resources.require("Deployment", NS, "snapshot-controller");
        resources.require("DaemonSet", NS, "csi-nfs-node");
        resources.require("CSIDriver", "", NFS_DRIVER);
        // 切换过默认类时即使暂无 PVC 也会影响后续创建，必须由管理员先切换。
        checkClasses(resources);
        // 卷快照和组快照可能来自其他 CSI 驱动，不能只筛选 nfs.csi.k8s.io。
        checkSnapshots(resources);
        // 未绑定的 PVC、已释放的 PV 和节点上的挂载也要逐一核查。
        checkVolumes(resources);
        // 零副本 StatefulSet、临时卷及内联 CSI 不一定已有对应 PVC。
        UninstallWorkloads.check(resources, CsiNfsUninstall::usesDriver);
    }

    private static boolean allowed(UninstallObject object) {
        String name = object.name();
        if (!object.namespace().isEmpty() && !NS.equals(object.namespace())) {
            return false;
        }
        return switch (object.kind()) {
            case "StorageClass" -> NFS_STORAGE_CLASS.equals(name);
            case "VolumeSnapshotClass" -> SNAPSHOT.equals(name);
            case "CSIDriver" -> NFS_DRIVER.equals(name);
            case "ClusterRole" -> ROLES.contains(name);
            case "ClusterRoleBinding" -> BINDINGS.contains(name);
            case "Role", "RoleBinding" -> "snapshot-controller-leaderelection".equals(name);
            case "Deployment" -> "csi-nfs-controller".equals(name) || "snapshot-controller".equals(name);
            case "DaemonSet" -> "csi-nfs-node".equals(name);
            case "ServiceAccount" -> Set.of("csi-nfs-controller-sa", "csi-nfs-node-sa", "snapshot-controller").contains(name);
            default -> false;
        };
    }

    private static void checkClasses(UninstallResources resources) {
        JsonNode storage = resources.require("StorageClass", "", NFS_STORAGE_CLASS);
        JsonNode snapshot = resources.require("VolumeSnapshotClass", "", SNAPSHOT);
        if (!NFS_DRIVER.equals(storage.path("provisioner").asString(""))
                || !NFS_DRIVER.equals(snapshot.path("driver").asString(""))) {
            throw invalid("NFS CSI 存储类或快照类");
        }
        JsonNode annotations = storage.at("/metadata/annotations");
        if ("true".equalsIgnoreCase(annotations.path("storageclass.kubernetes.io/is-default-class").asString(""))
                || "true".equalsIgnoreCase(annotations.path("storageclass.beta.kubernetes.io/is-default-class").asString(""))
                || "true".equalsIgnoreCase(snapshot.at("/metadata/annotations/snapshot.storage.kubernetes.io~1is-default-class")
                        .asString(""))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请先切换默认存储类或默认快照类，再卸载 NFS CSI");
        }
        boolean found = false;
        for (JsonNode type : resources.list(STORAGE, "StorageClass", "storageclasses")) {
            if (resources.contains("StorageClass", type)) {
                found = true;
                continue;
            }
            if (type.path("provisioner").asString("").isBlank() || NFS_DRIVER.equals(type.path("provisioner").asString(""))) {
                throw busy("StorageClass", type);
            }
        }
        if (!found) {
            throw invalid("StorageClass");
        }
    }

    private static void checkSnapshots(UninstallResources resources) {
        boolean found = false;
        for (String crd : resources.definitions().keySet()) {
            if (!crd.endsWith(SNAPSHOT_SUFFIX) && !crd.endsWith(".groupsnapshot.storage.k8s.io")) {
                continue;
            }
            JsonNode items = resources.instances(crd);
            String kind = resources.definitions().get(crd).at("/spec/names/kind").asString();
            if ("VolumeSnapshotClass".equals(kind) && items.size() == 1 && resources.contains(kind, items.get(0))) {
                found = true;
                continue;
            }
            if (!items.isEmpty()) {
                throw busy(kind, otherSnapshot(resources, kind, items));
            }
        }
        if (!found) {
            throw invalid("VolumeSnapshotClass");
        }
    }

    /** 阻断提示优先定位本次发布以外的快照类。 */
    private static JsonNode otherSnapshot(UninstallResources resources, String kind, JsonNode items) {
        return items.values().stream().filter(item -> !resources.contains(kind, item)).findFirst()
                .orElseThrow(() -> invalid(kind));
    }

    private static void checkVolumes(UninstallResources resources) {
        for (JsonNode pv : resources.list("v1", "PersistentVolume", "persistentvolumes")) {
            if (usesVolume(pv)) {
                throw busy("PersistentVolume", pv);
            }
        }
        for (JsonNode pvc : resources.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims")) {
            if (usesVolume(pvc)) {
                throw busy("PersistentVolumeClaim", pvc);
            }
        }
        for (JsonNode attachment : resources.list(STORAGE, "VolumeAttachment", "volumeattachments")) {
            JsonNode spec = attachment.path("spec");
            if (spec.path("attacher").asString("").isBlank() || NFS_DRIVER.equals(spec.path("attacher").asString(""))
                    || usesCsi(spec.at("/source/inlineVolumeSpec"))) {
                throw busy("VolumeAttachment", attachment);
            }
        }
    }

    private static boolean usesDriver(Workload workload) {
        JsonNode claims = workload.resource().at("/spec/volumeClaimTemplates");
        JsonNode volumes = workload.template().at("/spec/volumes");
        if (!claims.isMissingNode() && !claims.isArray() || !volumes.isMissingNode() && !volumes.isArray()) {
            throw invalid(workload.kind());
        }
        for (JsonNode claim : claims) {
            if (usesVolume(claim)) {
                return true;
            }
        }
        for (JsonNode volume : volumes) {
            if (!volume.isObject() || usesCsi(volume) || volume.has("ephemeral")
                    && usesVolume(volume.at("/ephemeral/volumeClaimTemplate"))) {
                return true;
            }
        }
        return false;
    }

    /** 按类名、驱动和旧供应器注解同时检查，原生 NFS 卷不使用 CSI 插件。 */
    private static boolean usesVolume(JsonNode volume) {
        JsonNode spec = volume.path("spec");
        JsonNode annotations = volume.at("/metadata/annotations");
        if (!spec.isObject() || !annotations.isMissingNode() && !annotations.isObject()) {
            throw invalid("卷或卷声明");
        }
        return usesCsi(spec) || NFS_STORAGE_CLASS.equals(spec.path("storageClassName").asString(""))
                || NFS_STORAGE_CLASS.equals(annotations.path("volume.beta.kubernetes.io/storage-class").asString(""))
                || NFS_DRIVER.equals(annotations.path("pv.kubernetes.io/provisioned-by").asString(""))
                || NFS_DRIVER.equals(annotations.path("volume.kubernetes.io/storage-provisioner").asString(""))
                || NFS_DRIVER.equals(annotations.path("volume.beta.kubernetes.io/storage-provisioner").asString(""))
                || "VolumeSnapshot".equals(spec.at("/dataSource/kind").asString(""))
                || "VolumeSnapshot".equals(spec.at("/dataSourceRef/kind").asString(""));
    }

    private static boolean usesCsi(JsonNode spec) {
        String driver = spec.at("/csi/driver").asString("");
        return spec.has("csi") && (driver.isBlank() || NFS_DRIVER.equals(driver));
    }
}
