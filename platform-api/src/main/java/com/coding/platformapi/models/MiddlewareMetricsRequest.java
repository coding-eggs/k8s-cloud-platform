package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/instance/metrics} 的请求体：实例的四张指标图（start/end 为 unix 秒）。 */
@Schema(description = "中间件实例监控指标查询条件")
@Data
public class MiddlewareMetricsRequest {

    @Schema(description = "实例标识")
    private String instanceId;

    /** 仅管理员代管轨使用；租户轨以 token 为准 */
    @Schema(description = "租户标识，管理员代管时使用，租户请求以令牌为准")
    private String tenantId;

    @Schema(description = "指标查询起始时间")
    private Long start;

    @Schema(description = "指标查询结束时间")
    private Long end;
}
