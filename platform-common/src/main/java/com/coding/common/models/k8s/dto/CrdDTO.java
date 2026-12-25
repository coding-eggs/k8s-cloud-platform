package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 定义清单不携带 schema 或实例内容，YAML 按需读取。
 *
 * @param name CRD 名称
 * @param group 自定义资源 API 组
 * @param kind 自定义资源类型
 * @param scope 资源作用域
 * @param servedVersions 对外提供服务的版本
 * @param storageVersion 当前写入使用的版本
 * @param storedVersions 状态中记录的已存储版本
 * @param state CRD 状态
 * @param reason 状态原因
 * @param createdAt 创建时间
 * @param releaseName Helm 发布名称
 * @param releaseNamespace Helm 发布命名空间
 * @param managedBy 资源管理方
 * @param component 关联组件
 * @param owner 归属信息
 * @param controller 控制器
 * @param controllerGroup 控制器所属组
 * @param conversionTarget 版本转换调用目标
 * @param conversionStatus 转换后端状态
 * @param serviceSource 转换服务来源
 */
@Schema(description = "自定义资源定义的版本、作用域与运行状态")
public record CrdDTO(
        @Schema(description = "CRD 名称") String name,
        @Schema(description = "自定义资源 API 组") String group,
        @Schema(description = "自定义资源类型") String kind,
        @Schema(description = "资源作用域") String scope,
        @Schema(description = "对外提供服务的版本") List<String> servedVersions,
        @Schema(description = "当前写入使用的版本") String storageVersion,
        @Schema(description = "状态中记录的已存储版本") List<String> storedVersions,
        @Schema(description = "CRD 状态") String state,
        @Schema(description = "状态原因") String reason,
        @Schema(description = "创建时间") String createdAt,
        @Schema(description = "Helm 发布名称") String releaseName,
        @Schema(description = "Helm 发布命名空间") String releaseNamespace,
        @Schema(description = "资源管理方") String managedBy,
        @Schema(description = "关联组件") String component,
        @Schema(description = "归属信息") String owner,
        @Schema(description = "控制器") String controller,
        @Schema(description = "控制器所属组") String controllerGroup,
        @Schema(description = "版本转换调用目标") String conversionTarget,
        @Schema(description = "转换后端状态") String conversionStatus,
        @Schema(description = "转换服务来源") ExtensionSourceDTO serviceSource) {
    /**
     * 自定义资源查询条件。
     *
     * @param clusterId 集群标识
     * @param crdName 自定义资源定义名称
     * @param namespace 命名空间名称
     * @param name 实例名称
     * @param continueToken 继续查询下一页的令牌
     */
    @Schema(name = "CrdQuery", description = "自定义资源定义与实例查询条件")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "自定义资源定义名称") String crdName,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "实例名称") String name,
            @Schema(description = "继续查询下一页的令牌") String continueToken) {}
    /**
     * 自定义资源实例视图。
     *
     * @param name 自定义资源实例名称
     * @param namespace 命名空间名称
     * @param createdAt 创建时间
     * @param owner 实例归属信息
     */
    @Schema(description = "自定义资源实例的名称与归属信息")
    public record Instance(
            @Schema(description = "自定义资源实例名称") String name,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "创建时间") String createdAt,
            @Schema(description = "实例归属信息") String owner) {}
    /**
     * 自定义资源实例的分页结果。
     *
     * @param items 当前页实例
     * @param continueToken 下一页查询令牌
     * @param remaining 剩余实例数
     */
    @Schema(description = "自定义资源实例分页结果与续查令牌")
    public record Page(
            @Schema(description = "当前页实例") List<Instance> items,
            @Schema(description = "下一页查询令牌") String continueToken,
            @Schema(description = "剩余实例数") Long remaining) {}
}
