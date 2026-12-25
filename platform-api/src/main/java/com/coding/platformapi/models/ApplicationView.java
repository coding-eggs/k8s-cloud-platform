package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/** 应用的对外视图。 */
@Schema(description = "应用基本信息与发布状态")
@Data
public class ApplicationView {

    @Schema(description = "应用标识")
    private String id;

    @Schema(description = "租户标识")
    private String tenantId;

    @Schema(description = "集群标识")
    private String clusterId;

    /** 集群名（列表跨集群展示用；集群已删除时为 null，前端退回 clusterId） */
    @Schema(description = "集群名（列表跨集群展示用；集群已删除时为 null，前端退回 clusterId）")
    private String clusterName;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "应用名称")
    private String name;

    @Schema(description = "用于生成资源名称的应用短名")
    private String slug;

    @Schema(description = "显示名称")
    private String displayName;

    @Schema(description = "描述信息")
    private String description;

    @Schema(description = "应用状态")
    private String status;

    /** 线上发布号；0 或空 = 尚未发布 */
    @Schema(description = "线上发布号；0 或空 = 尚未发布")
    private Integer liveReleaseNo;

    @Schema(description = "创建时间")
    private Date createdAt;

    @Schema(description = "更新时间")
    private Date updatedAt;
}
