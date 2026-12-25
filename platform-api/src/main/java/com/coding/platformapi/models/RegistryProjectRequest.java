package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 租户镜像项目端点入参：list/sync 只用 clusterId；rebuild 还要 tenantId（空 = 平台共享）。 */
@Schema(description = "租户镜像项目查询或同步请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RegistryProjectRequest {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
}
