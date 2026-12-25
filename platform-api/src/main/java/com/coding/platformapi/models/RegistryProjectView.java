package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/** 管理员看到的「租户镜像项目」一行（Harbor 组件面板）。 */
@Schema(description = "租户镜像项目与同步状态")
@Data
public class RegistryProjectView {
    @Schema(description = "镜像项目记录标识")
    private String id;
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "租户名称")
    private String tenantName;
    @Schema(description = "镜像仓库主机地址")
    private String host;
    @Schema(description = "项目名称")
    private String projectName;
    @Schema(description = "凭据标识")
    private String credentialId;
    /** SYNCING / READY / ERROR */
    @Schema(description = "状态（SYNCING / READY / ERROR）")
    private String status;
    @Schema(description = "同步结果说明")
    private String message;
    @Schema(description = "最近同步时间")
    private Date lastSyncedAt;
}
