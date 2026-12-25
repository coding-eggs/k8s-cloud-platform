package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 创建应用：只建台账；服务与依赖创建后在应用页添加。 */
@Schema(description = "新建应用的基本信息，不包含后续添加的服务和依赖")
@Data
public class ApplicationCreateRequest {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "应用名称")
    private String name;

    @Schema(description = "显示名称")
    private String displayName;

    @Schema(description = "描述信息")
    private String description;

    /** 管理员代管轨显式指定租户；租户轨以 token 为准。 */
    @Schema(description = "管理员代管轨显式指定租户；租户轨以 token 为准")
    private String tenantId;
}
