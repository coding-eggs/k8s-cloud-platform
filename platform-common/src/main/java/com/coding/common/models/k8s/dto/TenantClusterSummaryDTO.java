package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/**
 * 租户概览里「一个集群」的小计行（{@link TenantOverviewDTO#getClusters()}）。
 * <p>{@code namespaceCount} 是**范围**（分配表里该集群下属于本租户的命名空间数），
 * 不因集群取不到数而变；{@code available=false} 时 {@code total} 为 null（本页少算这一块，并显式标记）。
 */
@Schema(description = "租户在单个集群中的资源统计摘要")
@Data
public class TenantClusterSummaryDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    /** 分配表查询关联的集群名。 */
    @Schema(description = "分配表查询关联的集群名")
    private String clusterName;

    /** 该集群下属于本租户的命名空间数（=范围，来自分配表）。 */
    @Schema(description = "该集群下属于本租户的命名空间数（=范围，来自分配表）")
    private int namespaceCount;

    /** 只要有一个命名空间返回有效快照就为 true。 */
    @Schema(description = "只要有一个命名空间返回有效快照就为 true")
    private boolean available;

    /** 未纳入统计的命名空间和安全可展示的原因，空表示全部成功。 */
    @Schema(description = "未纳入统计的命名空间和安全可展示的原因，空表示全部成功")
    private Map<String, String> namespaceErrors;

    /** 该集群的切片小计；{@code available=false} 时为 null。 */
    @Schema(description = "该集群的切片小计；available=false 时为 null")
    private ClusterTotalDTO total;
}
