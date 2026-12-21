package com.coding.data.models.auth;

import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * 租户命名空间分配表
 * platform_tenant_namespace
 */
@Data
public class PlatformTenantNamespace implements Serializable {
    private String id;

    private String tenantId;

    private String clusterId;

    /** 列表查询从 k8s_cluster 读取，仅用于展示。 */
    private String clusterName;

    private String namespace;

    /**
     * 该分配使用的 RBAC 模板id（决定 RoleBinding 引用的 ClusterRole）
     */
    private String roleTemplateId;

    private Date createTime;
    /** UTC epoch milliseconds; null denotes a long-term allocation. */
    private Long expiresAt;
    private String namespaceUid;
    private String lifecycle;
    private String lifecycleError;
    private Long lifecycleAttemptAt;

    private static final long serialVersionUID = 1L;
}
