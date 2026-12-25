package com.coding.common.models.k8s.dto;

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
public record CrdDTO(String name, String group, String kind, String scope, List<String> servedVersions,
                     String storageVersion, List<String> storedVersions, String state, String reason,
                     String createdAt, String releaseName, String releaseNamespace, String managedBy,
                     String component, String owner, String controller, String controllerGroup,
                     String conversionTarget, String conversionStatus, ExtensionSourceDTO serviceSource) {
    /**
     * 自定义资源查询条件。
     *
     * @param clusterId 集群标识
     * @param crdName 自定义资源定义名称
     * @param namespace 命名空间名称
     * @param name 实例名称
     * @param continueToken 继续查询下一页的令牌
     */
    public record Query(String clusterId, String crdName, String namespace, String name, String continueToken) {}
    /**
     * 自定义资源实例视图。
     *
     * @param name 自定义资源实例名称
     * @param namespace 命名空间名称
     * @param createdAt 创建时间
     * @param owner 实例归属信息
     */
    public record Instance(String name, String namespace, String createdAt, String owner) {}
    /**
     * 自定义资源实例的分页结果。
     *
     * @param items 当前页实例
     * @param continueToken 下一页查询令牌
     * @param remaining 剩余实例数
     */
    public record Page(List<Instance> items, String continueToken, Long remaining) {}
}
