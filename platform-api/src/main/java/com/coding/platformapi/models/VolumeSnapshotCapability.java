package com.coding.platformapi.models;

import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionDTO;

import java.util.List;

/**
 * 卷快照门控 + 表单候选（{@code POST /volumesnapshots/capability}）。
 *
 * @param available      至少有一对存储类和快照类的驱动可用
 * @param reason         不可用的原因：{@code NO_CRD} / {@code NO_CLASS} 或驱动提示；可用时为 null
 * @param classes        快照类窄投影
 * @param storageClasses 每个存储类按 {@code provisioner == driver} 匹配到的快照类
 * @param warning 卷快照能力检查警告
 * @param snapshotApiAvailable 即使不能新建快照，也可能仍可查看和清理已有快照
 */
public record VolumeSnapshotCapability(boolean available,
                                       String reason,
                                       List<VolumeSnapshotClassOptionDTO> classes,
                                       List<StorageClassEntry> storageClasses,
                                       String warning,
                                       boolean snapshotApiAvailable) {

    public VolumeSnapshotCapability(boolean available, String reason, List<VolumeSnapshotClassOptionDTO> classes,
                                    List<StorageClassEntry> storageClasses, String warning) {
        this(available, reason, classes, storageClasses, warning, !NO_CRD.equals(reason));
    }

    public VolumeSnapshotCapability(boolean available, String reason, List<VolumeSnapshotClassOptionDTO> classes,
                                    List<StorageClassEntry> storageClasses) {
        this(available, reason, classes, storageClasses, null);
    }

    public static final String NO_CRD = "NO_CRD";

    public static final String NO_CLASS = "NO_CLASS";

    /**
     * 一个存储类及能给它的 PVC 打快照的快照类名（为空 = 这个存储类不支持快照）
     *
     * @param name 存储类名称
     * @param provisioner 存储供应器
     * @param snapshotClasses 对应的卷快照类
     * @param unavailableReason 不可用原因
     * @param warning 存储类检查警告
     */
    public record StorageClassEntry(String name, String provisioner, List<String> snapshotClasses,
                                    String unavailableReason, String warning) {
    }
}
