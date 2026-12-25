package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 删除实例里的一个账号（内置账号拒绝删除）。 */
@Schema(description = "中间件实例账号删除请求")
@Data
public class MiddlewareUserDeleteRequestDTO {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称")
    private String name;

    @Schema(description = "用户名")
    private String username;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}
