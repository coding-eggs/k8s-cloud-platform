package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** platform-api → k8s-server：批量判定 Operator 状态。codes 为空 = 全部已知中间件。 */
@Schema(description = "中间件 Operator 状态查询请求")
@Data
public class MiddlewareOperatorStatusRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "待查询的中间件产品编码")
    private List<String> codes;
}
