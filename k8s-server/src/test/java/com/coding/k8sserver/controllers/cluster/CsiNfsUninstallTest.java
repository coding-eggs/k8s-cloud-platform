package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.coding.k8sserver.controllers.cluster.UninstallFixture.APPS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.metadata;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.object;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.path;

/** 平台还安装了共享 snapshot-controller，其他驱动的快照也会阻断 NFS CSI 卸载。 */
class CsiNfsUninstallTest {
    private static final String STORAGE = "storage.k8s.io/v1";
    private static final String DRIVER = "nfs.csi.k8s.io";
    private static final String CLASS = "nfs-csi";
    private static final String SNAP = "snapshot.storage.k8s.io";
    private static final String NS = "kube-system";
    private static final String SNAP_CLASS = "nfs-csi-snapclass";
    private static final String NFS = "csi-driver-nfs";
    private UninstallFixture f;
    private Map<String, Object> storage;
    private Map<String, Object> snapshot;

    @BeforeEach
    void setup() throws IOException {
        f = new UninstallFixture(NFS, new ComponentUninstallTarget(NS, "platform-csi-driver-nfs", NFS, "4.13.6"), NFS);
        f.definition(SNAP, "v1", "VolumeSnapshot", "volumesnapshots", true, true);
        f.definition(SNAP, "v1", "VolumeSnapshotClass", "volumesnapshotclasses", false, true);
        f.definition(SNAP, "v1", "VolumeSnapshotContent", "volumesnapshotcontents", false, true);
        f.owned(APPS, "Deployment", "deployments", NS, "csi-nfs-controller", Map.of());
        f.owned(APPS, "Deployment", "deployments", NS, "snapshot-controller", Map.of());
        f.owned(APPS, "DaemonSet", "daemonsets", NS, "csi-nfs-node", Map.of());
        f.owned(STORAGE, "CSIDriver", "csidrivers", null, DRIVER, Map.of());
        storage = f.owned(STORAGE, "StorageClass", "storageclasses", null, CLASS, Map.of("provisioner", DRIVER));
        snapshot = f.owned(SNAP + "/v1", "VolumeSnapshotClass", "volumesnapshotclasses", null, SNAP_CLASS,
                Map.of("driver", DRIVER));
        f.list(STORAGE, "StorageClass", "storageclasses", List.of(storage));
        f.list(SNAP + "/v1", "VolumeSnapshotClass", "volumesnapshotclasses", List.of(snapshot));
        f.list("v1", "PersistentVolume", "persistentvolumes", List.of());
        f.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims", List.of());
        f.list(STORAGE, "VolumeAttachment", "volumeattachments", List.of());
        f.noWorkloads();
        f.publish();
    }

    @AfterEach
    void close() {
        f.close();
    }

    /** 原生 NFS 和其他供应器的普通卷无需 NFS CSI，不应误拦。 */
    @Test
    void keepsIndependentNativeNfsAndOtherDrivers() {
        Map<String, Object> nativeNfs = Map.of("nfs", Map.of("server", "example.test", "path", "/mnt"));
        f.workload("v1", "Pod", "pods", Map.of("spec", Map.of("volumes", List.of(nativeNfs))));
        f.list("v1", "PersistentVolume", "persistentvolumes", List.of(
                object("v1", "PersistentVolume", null, "old", Map.of("spec", nativeNfs))));
        f.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims", List.of(object("v1",
                "PersistentVolumeClaim", "tenant", "db", Map.of("spec", Map.of("storageClassName", "other")))));
        f.list(STORAGE, "StorageClass", "storageclasses", List.of(storage,
                object(STORAGE, "StorageClass", null, "other", Map.of("provisioner", "another.driver"))));
        f.removesOnce();
    }

    @ParameterizedTest
    @ValueSource(strings = {"class", "pv", "driver", "pending", "legacy", "snapshotSource",
            "attachment", "attachmentSpec", "ephemeral", "claimTemplate", "pvAnnotation", "pvcAnnotation"})
    void storedClaimsAttachmentsAndTemplatesBlockEvenWithoutPods(String type) {
        switch (type) {
            case "class" -> f.list(STORAGE, "StorageClass", "storageclasses", List.of(storage,
                    object(STORAGE, "StorageClass", null, "extra", Map.of("provisioner", DRIVER))));
            case "pv" -> volume("PersistentVolume", Map.of("storageClassName", CLASS), Map.of());
            case "driver" -> volume("PersistentVolume", Map.of("csi", Map.of("driver", DRIVER)), Map.of());
            case "pending" -> volume("PersistentVolumeClaim", Map.of("storageClassName", CLASS), Map.of());
            case "legacy" -> volume("PersistentVolumeClaim", Map.of(),
                    Map.of("volume.beta.kubernetes.io/storage-class", CLASS));
            case "snapshotSource" -> volume("PersistentVolumeClaim", Map.of("dataSourceRef",
                    Map.of("apiGroup", SNAP, "kind", "VolumeSnapshot", "name", "source")), Map.of());
            case "pvAnnotation" -> volume("PersistentVolume", Map.of(), Map.of("pv.kubernetes.io/provisioned-by", DRIVER));
            case "pvcAnnotation" -> volume("PersistentVolumeClaim", Map.of(),
                    Map.of("volume.kubernetes.io/storage-provisioner", DRIVER));
            case "attachment" -> attachment(Map.of("attacher", DRIVER));
            case "attachmentSpec" -> attachment(Map.of("attacher", "other", "source", Map.of(
                    "inlineVolumeSpec", Map.of("csi", Map.of("driver", DRIVER)))));
            case "ephemeral" -> f.workload("batch/v1", "CronJob", "cronjobs", Map.of("spec", Map.of("volumes",
                    List.of(Map.of("ephemeral", Map.of("volumeClaimTemplate", Map.of("spec",
                            Map.of("storageClassName", CLASS))))))));
            case "claimTemplate" -> f.list(APPS, "StatefulSet", "statefulsets", List.of(object(APPS,
                    "StatefulSet", "other", "db", Map.of("spec", Map.of("replicas", 0, "template", Map.of("spec", Map.of()),
                    "volumeClaimTemplates", List.of(Map.of("spec", Map.of("storageClassName", CLASS))))))));
            default -> throw new AssertionError(type);
        }
        f.blocked("仍在使用");
    }

    private void volume(String kind, Map<String, ?> spec, Map<String, String> annotations) {
        boolean pvc = "PersistentVolumeClaim".equals(kind);
        Map<String, Object> value = object("v1", kind, pvc ? "other" : null, "busy", Map.of("spec", spec));
        metadata(value).put("annotations", annotations);
        f.list("v1", kind, pvc ? "persistentvolumeclaims" : "persistentvolumes", List.of(value));
    }

    private void attachment(Map<String, ?> spec) {
        f.list(STORAGE, "VolumeAttachment", "volumeattachments",
                List.of(object(STORAGE, "VolumeAttachment", null, "attach", Map.of("spec", spec))));
    }

    @ParameterizedTest
    @CsvSource({"v1,Pod,pods", "v1,PodTemplate,podtemplates", "v1,ReplicationController,replicationcontrollers",
            "apps/v1,Deployment,deployments", "apps/v1,DaemonSet,daemonsets", "apps/v1,ReplicaSet,replicasets",
            "apps/v1,StatefulSet,statefulsets", "batch/v1,Job,jobs", "batch/v1,CronJob,cronjobs"})
    void checksInlineVolumesInEveryPodTemplate(String version, String kind, String plural) {
        f.workload(version, kind, plural, Map.of("spec", Map.of("volumes", List.of(Map.of("emptyDir", Map.of()),
                Map.of("csi", Map.of("driver", DRIVER))))));
        f.blocked("tenant-b/consumer");
    }

    @ParameterizedTest
    @CsvSource({"VolumeSnapshot,volumesnapshots", "VolumeSnapshotContent,volumesnapshotcontents",
            "VolumeSnapshotClass,volumesnapshotclasses", "VolumeGroupSnapshot,volumegroupsnapshots"})
    void aSharedControllerCannotBeRemovedUnderOtherDrivers(String kind, String plural) {
        boolean group = kind.startsWith("VolumeGroup");
        if (group) {
            f.definition("groupsnapshot.storage.k8s.io", "v1beta1", kind, plural, true, false);
        }
        String api = group ? "groupsnapshot.storage.k8s.io/v1beta1" : SNAP + "/v1";
        Map<String, Object> other = object(api, kind, kind.endsWith("Snapshot") ? "tenant" : null,
                "unrelated", Map.of("driver", "other.driver"));
        f.list(api, kind, plural, "VolumeSnapshotClass".equals(kind) ? List.of(snapshot, other) : List.of(other));
        f.blocked("unrelated");
    }

    @ParameterizedTest
    @ValueSource(strings = {"defaultClass", "betaDefault", "snapshotDefault", "wrongDriver", "wrongProvisioner",
            "snapshotController", "unknownClaim", "snapshotClass", "forbidden", "missing", "badList"})
    void failClosedOnUnknownStorageOrDefaults(String reason) {
        switch (reason) {
            case "defaultClass" -> setDefault(storage, "storageclass.kubernetes.io/is-default-class");
            case "betaDefault" -> setDefault(storage, "storageclass.beta.kubernetes.io/is-default-class");
            case "snapshotDefault" -> setDefault(snapshot, "snapshot.storage.kubernetes.io/is-default-class");
            case "wrongDriver" -> snapshot.put("driver", "other.driver");
            case "wrongProvisioner" -> storage.put("provisioner", "other.driver");
            case "snapshotController" -> f.api.absent(path(APPS, "namespaces/kube-system/deployments/snapshot-controller"));
            case "unknownClaim" -> f.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims", List.of(
                    object("v1", "PersistentVolumeClaim", "tenant", "bad", Map.of())));
            case "snapshotClass" -> f.list(SNAP + "/v1", "VolumeSnapshotClass", "volumesnapshotclasses", List.of());
            case "forbidden" -> f.api.forbid(path("v1", "persistentvolumes"));
            case "missing" -> f.api.absent(path("batch/v1", "cronjobs"));
            case "badList" -> f.api.get(path("v1", "pods"), Map.of("kind", "PodList", "apiVersion", "v1"));
            default -> throw new AssertionError(reason);
        }
        f.api.get(path(STORAGE, "storageclasses/" + CLASS), storage);
        f.api.get(path(SNAP + "/v1", "volumesnapshotclasses/" + SNAP_CLASS), snapshot);
        f.blocked("");
    }

    private static void setDefault(Map<String, Object> resource, String key) {
        metadata(resource).put("annotations", Map.of(key, "true", "meta.helm.sh/release-namespace", NS,
                "meta.helm.sh/release-name", "platform-csi-driver-nfs"));
    }

    @Test
    void aNewClaimAfterBatchValidationPreventsHelm() {
        f.changesBeforeHelm(() -> volume("PersistentVolumeClaim", Map.of("storageClassName", CLASS), Map.of()));
    }
}
