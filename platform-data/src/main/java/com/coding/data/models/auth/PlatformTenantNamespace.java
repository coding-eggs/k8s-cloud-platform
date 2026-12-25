package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * 租户命名空间分配表
 * platform_tenant_namespace
 */
@Schema(description = "租户与命名空间的分配关系及生命周期")
@Data
public class PlatformTenantNamespace implements Serializable {
    @Schema(description = "命名空间分配记录标识")
    private String id;

    @Schema(description = "租户标识")
    private String tenantId;

    @Schema(description = "集群标识")
    private String clusterId;

    /** 列表查询从 k8s_cluster 读取，仅用于展示。 */
    @Schema(description = "列表查询从 k8s_cluster 读取，仅用于展示")
    private String clusterName;

    @Schema(description = "命名空间名称")
    private String namespace;

    /**
     * 该分配使用的 RBAC 模板id（决定 RoleBinding 引用的 ClusterRole）
     */
    @Schema(description = "该分配使用的 RBAC 模板id（决定 RoleBinding 引用的 ClusterRole）")
    private String roleTemplateId;

    @Schema(description = "创建时间")
    private Date createTime;
    /** UTC epoch milliseconds; null denotes a long-term allocation. */
    @Schema(description = "分配到期时间（UTC 毫秒时间戳），为空表示长期分配")
    private Long expiresAt;
    @Schema(description = "命名空间 UID")
    private String namespaceUid;
    @Schema(description = "生命周期阶段")
    private String lifecycle;
    @Schema(description = "生命周期处理错误")
    private String lifecycleError;
    @Schema(description = "最近一次处理尝试时间")
    private Long lifecycleAttemptAt;

    private static final long serialVersionUID = 1L;
}
