package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/instance/rename} 的请求体（只改显示名，不碰集群）。 */
@Schema(description = "中间件实例重命名请求")
@Data
public class MiddlewareRenameRequest {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "显示名称")
    private String displayName;

    /** 仅管理员代管轨使用；租户轨以 token 为准 */
    @Schema(description = "租户标识，管理员代管时使用，租户请求以令牌为准")
    private String tenantId;
}
