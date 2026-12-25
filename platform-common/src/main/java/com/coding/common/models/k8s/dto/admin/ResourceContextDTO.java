package com.coding.common.models.k8s.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 资源管理上下文级联数据（platform-web 顶栏 chip：租户 → 集群 → 命名空间）
 * 全部来自平台 DB（分配表），不查 K8s
 */
@Schema(description = "租户、集群与命名空间的级联选择数据")
@Data
public class ResourceContextDTO {

    @Schema(description = "租户列表")
    private List<TenantNode> tenants = new ArrayList<>();

    /** 资源上下文中的租户节点。 */
    @Schema(description = "资源选择上下文中的租户及关联集群")
    @Data
    public static class TenantNode {
        @Schema(description = "租户标识")
        private String tenantId;
        @Schema(description = "租户名称")
        private String name;
        /** 1=启用 0=停用（停用的租户不展示其集群） */
        @Schema(description = "1=启用 0=停用（停用的租户不展示其集群）")
        private Integer status;
        @Schema(description = "租户关联的集群")
        private List<ClusterNode> clusters = new ArrayList<>();
    }

    /** 资源上下文中的集群节点。 */
    @Schema(description = "资源选择上下文中的集群及关联命名空间")
    @Data
    public static class ClusterNode {
        @Schema(description = "集群标识")
        private String clusterId;
        @Schema(description = "集群名称")
        private String clusterName;
        /** 集群 IP 栈：IPV4 / IPV6 / IPV4_AND_IPV6（决定 Service 编辑器是否展示双栈表单） */
        @Schema(description = "集群 IP 栈：IPV4 / IPV6 / IPV4_AND_IPV6（决定 Service 编辑器是否展示双栈表单）")
        private String ipStack;
        @Schema(description = "集群下的命名空间")
        private List<String> namespaces = new ArrayList<>();
    }

}
