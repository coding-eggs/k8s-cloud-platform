package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/** platform-api → k8s-server：批量读实例状态。 */
@Schema(description = "中间件实例状态查询请求")
@Data
public class MiddlewareStatusRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "中间件产品编码")
    private String code;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称列表")
    private List<String> names;

    /**
     * 实例名 → 实例 id。用来按平台自己的标签
     * {@code platform.coding/middleware-instance=<id>} 找 Pod：
     * Redis 哨兵形态的数据 Pod 与哨兵 Pod 的 app 标签不同，按名字拼集合式 selector
     * 在 fabric8 里不可靠（真集群验证：只命中 2 个）。
     */
    @Schema(description = "实例名 → 实例 id")
    private Map<String, String> instanceIds;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}
