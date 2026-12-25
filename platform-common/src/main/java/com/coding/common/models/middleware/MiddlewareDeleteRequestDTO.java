package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** platform-api → k8s-server：删除实例。 */
@Schema(description = "从目标集群删除中间件实例的请求")
@Data
public class MiddlewareDeleteRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "中间件产品编码")
    private String code;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称")
    private String name;

    /** 实例台账 id：用于按平台标签删 PVC */
    @Schema(description = "实例台账 id：用于按平台标签删 PVC")
    private String instanceId;

    /** true = 保留 PVC（数据不删）；false = 一并删除 */
    @Schema(description = "true = 保留 PVC（数据不删）；false = 一并删除")
    private boolean keepPvc;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}
