package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/operator/install} 的请求体（管理员）。 */
@Schema(description = "中间件 Operator 安装请求")
@Data
public class MiddlewareOperatorInstallRequest {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "中间件产品编码")
    private String code;
}
