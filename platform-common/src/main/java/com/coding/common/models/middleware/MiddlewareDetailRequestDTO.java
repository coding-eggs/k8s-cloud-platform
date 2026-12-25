package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** platform-api → k8s-server：读一个实例的实时对象（详情页用）。 */
@Schema(description = "中间件实例资源详情查询请求")
@Data
public class MiddlewareDetailRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    /** 中间件 code（决定适配器的 contexts / selector） */
    @Schema(description = "中间件 code（决定适配器的 contexts / selector）")
    private String code;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 平台生成的 CR 名 */
    @Schema(description = "平台生成的 CR 名")
    private String name;

    /** 平台实例 id（PVC 选择器要用） */
    @Schema(description = "平台实例 id（PVC 选择器要用）")
    private String instanceId;

    /** 管理员代管轨的租户；租户轨以 token 为准 */
    @Schema(description = "管理员代管轨的租户；租户轨以 token 为准")
    private String tenantId;
}
