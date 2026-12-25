package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 新建应用表单的可选项。 */
@Schema(description = "创建应用时可选的部署目标")
@Data
public class ApplicationOptionsView {

    /** 当前租户在该集群分到的命名空间（请求带了 clusterId 时才有意义） */
    @Schema(description = "当前租户在该集群分到的命名空间（请求带了 clusterId 时才有意义）")
    private List<String> namespaces;

    /**
     * 可选的「集群 + 命名空间」组合 —— 应用列表按租户跨集群展示（2026-11-13 起不挂顶栏），
     * 新建时在表单里一次选定集群和命名空间。按集群名、命名空间排序。
     */
    @Schema(description = "可选的「集群 + 命名空间」组合")
    private List<Target> targets;

    /** 应用可选择的部署目标。 */
    @Data
    @Schema(name = "ApplicationDeploymentTarget", description = "应用可部署的集群与命名空间组合")
    public static class Target {
        @Schema(description = "集群标识")
        private String clusterId;
        @Schema(description = "集群名称")
        private String clusterName;
        @Schema(description = "命名空间名称")
        private String namespace;
    }
}
