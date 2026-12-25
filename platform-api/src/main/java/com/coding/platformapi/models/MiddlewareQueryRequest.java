package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 列表/详情的查询条件。 */
@Schema(description = "中间件实例列表及详情查询条件")
@Data
public class MiddlewareQueryRequest {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "中间件产品编码")
    private String code;
    @Schema(description = "实例标识")
    private String instanceId;
    @Schema(description = "操作记录标识")
    private Long operationId;
    /** 仅管理员代管轨使用 */
    @Schema(description = "租户标识，管理员代管时使用，租户请求以令牌为准")
    private String tenantId;
    /** 列表按命名空间收窄（空 = 该集群下全部）；顶栏级联选中的那一层 */
    @Schema(description = "列表按命名空间收窄（空 = 该集群下全部）；顶栏级联选中的那一层")
    private String namespace;
}
