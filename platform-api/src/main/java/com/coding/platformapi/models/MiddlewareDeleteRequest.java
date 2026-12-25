package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/instance/delete} 的请求体。 */
@Schema(description = "中间件实例删除请求")
@Data
public class MiddlewareDeleteRequest {
    @Schema(description = "实例标识")
    private String instanceId;
    /** true = 保留 PVC（数据不删） */
    @Schema(description = "true = 保留 PVC（数据不删）")
    private boolean keepPvc = true;
    @Schema(description = "租户标识")
    private String tenantId;
}
