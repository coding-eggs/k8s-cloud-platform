package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/instance/expose/update} 的请求体：一个端点改成 NONE / GATEWAY / NODEPORT，立即生效。 */
@Schema(description = "中间件端点的对外访问配置请求")
@Data
public class MiddlewareExposeRequest {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "需要调整暴露方式的端点键")
    private String endpointKey;

    /** NONE / GATEWAY / NODEPORT */
    @Schema(description = "模式（NONE / GATEWAY / NODEPORT）")
    private String mode;

    /** 仅管理员代管轨使用；租户轨以 token 为准 */
    @Schema(description = "租户标识，管理员代管时使用，租户请求以令牌为准")
    private String tenantId;
}
