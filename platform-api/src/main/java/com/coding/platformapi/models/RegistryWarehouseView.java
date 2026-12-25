package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 镜像仓库页左栏的一行：一个 {@code host[:port]}（内置档用 {@code builtin:dockerhub} 当 id）。
 *
 * <p>⚠️ 「仓库」不是一张表 —— 它是 Harbor 安装记录 ∪ 凭据行 ∪ 内置档的聚合视角
 * （spec §5）。所以本类没有对应的 mapper。
 *
 * @param id 仓库标识
 * @param host 仓库主机地址
 * @param kind 仓库类别
 * @param origin 仓库来源
 * @param displayName 仓库显示名称
 * @param clusterId 集群标识
 * @param exposeMode 对外暴露方式
 * @param connectionCount 关联连接数
 * @param projectCount 项目数
 * @param health 健康状态
 * @param message 健康检查说明
 * @param componentIssue 组件异常信息
 * @param componentWarning 组件警告信息
 */
@Schema(description = "镜像仓库（按 host 聚合的只读视图）")
public record RegistryWarehouseView(
        @Schema(description = "内置档为 builtin:dockerhub，其余为 host[:port]") String id,
        @Schema(description = "仓库主机地址") String host,
        @Schema(description = "HARBOR / DOCKER") String kind,
        @Schema(description = "INSTALLED（组件安装记录）/ CREDENTIAL（凭据行）/ BUILTIN（内置档）")
        String origin,
        @Schema(description = "仓库显示名称") String displayName,
        @Schema(description = "仅 INSTALLED 有值") String clusterId,
        @Schema(description = "仅 INSTALLED 有值") String exposeMode,
        @Schema(description = "关联连接数") int connectionCount,
        @Schema(description = "项目数") int projectCount,
        @Schema(description = "OK / ERROR") String health,
        @Schema(description = "健康检查说明") String message,
        @Schema(description = "平台 Harbor 的组件门禁原因，与上次连接测试错误分开") String componentIssue,
        @Schema(description = "平台 Harbor 仍可使用时的降级提示") String componentWarning) {
}
