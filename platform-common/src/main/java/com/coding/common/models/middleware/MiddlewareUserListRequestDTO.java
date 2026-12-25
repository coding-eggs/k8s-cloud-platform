package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 列实例账号的请求。 */
@Schema(description = "中间件实例账号列表查询条件")
@Data
public class MiddlewareUserListRequestDTO {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称")
    private String name;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}
