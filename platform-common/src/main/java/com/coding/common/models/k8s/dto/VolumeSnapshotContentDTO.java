package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * VolumeSnapshotContent DTO（snapshot.storage.k8s.io/v1，集群级，平台只读）。
 */
@Schema(description = "卷快照内容及其绑定信息")
@Data
@EqualsAndHashCode(callSuper = true)
public class VolumeSnapshotContentDTO extends BaseResources {

    @Schema(description = "驱动名称")
    private String driver;

    /** deletionPolicy：Delete / Retain */
    @Schema(description = "删除策略（deletionPolicy：Delete / Retain）")
    private String deletionPolicy;

    @Schema(description = "卷快照类名称")
    private String volumeSnapshotClassName;

    /** spec.volumeSnapshotRef.name */
    @Schema(description = "卷快照名称")
    private String snapshotName;

    /** spec.volumeSnapshotRef.namespace */
    @Schema(description = "卷快照所在的命名空间")
    private String snapshotNamespace;

    @Schema(description = "快照是否可用")
    private Boolean readyToUse;

    /** status.restoreSize，字节 */
    @Schema(description = "status.restoreSize，字节")
    private BigDecimal restoreSize;

    @Schema(description = "存储系统中的快照句柄")
    private String snapshotHandle;

    /**
     * 指向的快照已经不存在。k8s 层不填，由 platform-api 对照快照列表算出；
     * 对照失败时保持 null，不误标。
     */
    @Schema(description = "指向的快照已经不存在")
    private Boolean orphan;

    /** metadata.creationTimestamp */
    @Schema(description = "资源创建时间")
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/volumesnapshotcontents";
    }

}
