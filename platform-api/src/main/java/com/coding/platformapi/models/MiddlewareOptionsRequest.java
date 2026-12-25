package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/form-options} 的请求体。 */
@Schema(description = "中间件创建表单的选项查询条件")
@Data
public class MiddlewareOptionsRequest {

    @Schema(description = "集群标识")
    private String clusterId;

    /** 管理员代管轨显式指定的租户；租户轨以 token 为准 */
    @Schema(description = "管理员代管轨显式指定的租户；租户轨以 token 为准")
    private String tenantId;
}
