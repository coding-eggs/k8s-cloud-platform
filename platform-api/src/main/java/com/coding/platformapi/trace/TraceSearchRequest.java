package com.coding.platformapi.trace;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** trace 查询条件（Tempo TraceQL）。 */
@Schema(description = "Tempo 链路检索条件")
@Data
public class TraceSearchRequest {
    /**
     * 租户 id：平台管理员用顶栏/筛选器选中的租户；租户用户会被后端强制成自己的租户。
     * 解析成 {@code platform_tenant_namespace} 的 (集群, 命名空间) 条件。
     */
    @Schema(description = "租户 id：平台管理员用顶栏/筛选器选中的租户；租户用户会被后端强制成自己的租户")
    private String tenantId;
    /** 集群名（resource.cluster.name） */
    @Schema(description = "集群名（resource.cluster.name）")
    private String clusterName;
    /** 命名空间（resource.k8s.namespace.name） */
    @Schema(description = "命名空间（resource.k8s.namespace.name）")
    private String namespace;
    /** 服务名（resource.service.name） */
    @Schema(description = "服务名（resource.service.name）")
    private String serviceName;
    /** unix 秒；空 = 最近 1 小时 */
    @Schema(description = "unix 秒；空 = 最近 1 小时")
    private Long start;
    @Schema(description = "链路查询结束时间")
    private Long end;
    /** 默认 20，最大 200 */
    @Schema(description = "链路查询返回条数上限，默认 20，最大 200")
    private Integer limit;
    /** 只看包含 error 状态的 span 的 trace（TraceQL {@code status = error}） */
    @Schema(description = "只看包含 error 状态的 span 的 trace（TraceQL status = error）")
    private Boolean errorsOnly;
    /** 匹配耗时至少为该毫秒数的 span，0 表示不限。 */
    @Schema(description = "匹配耗时至少为该毫秒数的 span，0 表示不限")
    private Integer minDurationMs;
}
