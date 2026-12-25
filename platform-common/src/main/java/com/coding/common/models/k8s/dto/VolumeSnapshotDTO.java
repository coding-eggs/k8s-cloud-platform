package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * VolumeSnapshot DTO（snapshot.storage.k8s.io/v1，命名空间级）。
 * <p>写入只用 spec 两项（来源 PVC、快照类）；其余字段只在查询时返回，取自 status / metadata。
 * 快照创建后 spec 不可变，所以没有更新。
 */
@Schema(description = "持久卷快照及其就绪状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class VolumeSnapshotDTO extends BaseResources {
    @Schema(description = "卷快照 UID")
    private String uid;

    /** spec.source.persistentVolumeClaimName */
    @Schema(description = "源持久卷声明名称")
    private String sourcePvcName;

    /** spec.volumeSnapshotClassName；创建时由 platform-api 解析后写入 */
    @Schema(description = "spec.volumeSnapshotClassName；创建时由 platform-api 解析后写入")
    private String volumeSnapshotClassName;

    /** status.readyToUse；status 还没出现时为 null */
    @Schema(description = "status.readyToUse；status 还没出现时为 null")
    private Boolean readyToUse;

    /** status.restoreSize，字节；驱动可能不报（null）或报 0 */
    @Schema(description = "status.restoreSize，字节；驱动可能不报（null）或报 0")
    private BigDecimal restoreSize;

    /** status.error.message */
    @Schema(description = "错误信息")
    private String errorMessage;

    /** status.error.time */
    @Schema(description = "错误发生时间")
    private String errorTime;

    /** status.boundVolumeSnapshotContentName */
    @Schema(description = "绑定的卷快照内容名称")
    private String boundContentName;

    /** status.creationTime：存储后端真正打下快照的时间 */
    @Schema(description = "status.creationTime：存储后端真正打下快照的时间")
    private String snapshotTime;

    /** metadata.creationTimestamp */
    @Schema(description = "资源创建时间")
    private String creationTime;

    /** metadata.deletionTimestamp：非空表示正在删除 */
    @Schema(description = "metadata.deletionTimestamp：非空表示正在删除")
    private String deletionTimestamp;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/volumesnapshots";
    }

}
