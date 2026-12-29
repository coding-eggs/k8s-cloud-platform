package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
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
@Schema(description = "卷快照功能可用性与可选存储类")
public record VolumeSnapshotCapability(
        @Schema(description = "至少有一对存储类和快照类的驱动可用") boolean available,
        @Schema(description = "不可用的原因：NO_CRD / NO_CLASS 或驱动提示；可用时为 null") String reason,
        @Schema(description = "快照类窄投影") List<VolumeSnapshotClassOptionDTO> classes,
        @Schema(description = "每个存储类按 provisioner == driver 匹配到的快照类") List<StorageClassEntry> storageClasses,
        @Schema(description = "卷快照能力检查警告") String warning,
        @Schema(description = "即使不能新建快照，也可能仍可查看和清理已有快照") boolean snapshotApiAvailable) {

    /**
     * 仅在原因为 {@code NO_CRD} 时将快照 API 标为不可用。缺少匹配的驱动组合只影响新建快照的能力判定。
     *
     * @param available 是否有可用于创建快照的驱动组合
     * @param reason 不可用原因，可为 {@code null}
     * @param classes 卷快照类候选
     * @param storageClasses 存储类及其匹配的快照类
     * @param warning 快照能力检查中的提示信息
     */
    public VolumeSnapshotCapability(boolean available, String reason, List<VolumeSnapshotClassOptionDTO> classes,
                                    List<StorageClassEntry> storageClasses, String warning) {
        this(available, reason, classes, storageClasses, warning, !NO_CRD.equals(reason));
    }

    /**
     * 构建不带警告的快照能力结果，仍根据 {@code NO_CRD} 单独判断快照 API 的可用性。
     *
     * @param available 是否有可用于创建快照的驱动组合
     * @param reason 不可用原因，可为 {@code null}
     * @param classes 卷快照类候选
     * @param storageClasses 存储类及其匹配的快照类
     */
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
    @Schema(description = "存储类与适用于其持久卷声明的快照类")
    public record StorageClassEntry(
            @Schema(description = "存储类名称") String name,
            @Schema(description = "存储供应器") String provisioner,
            @Schema(description = "对应的卷快照类") List<String> snapshotClasses,
            @Schema(description = "不可用原因") String unavailableReason,
            @Schema(description = "存储类检查警告") String warning) {
    }
}
