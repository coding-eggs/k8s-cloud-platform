package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 应用相关查询的通用入参（列表 / 详情 / 选项 / 概览 / 发布查询共用）。 */
@Schema(description = "应用列表及详情查询条件")
@Data
public class ApplicationQueryRequest {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "应用标识")
    private String appId;

    @Schema(description = "租户标识")
    private String tenantId;
}
