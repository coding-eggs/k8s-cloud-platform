package com.coding.common.models.k8s.dto;

import java.util.List;

/** 定义清单不携带 schema 或实例内容，YAML 按需读取。 */
public record CrdDTO(String name, String group, String kind, String scope, List<String> servedVersions,
                     String storageVersion, List<String> storedVersions, String state, String reason,
                     String createdAt, String releaseName, String releaseNamespace, String managedBy,
                     String component, String owner, String controller, String controllerGroup,
                     String conversionTarget, String conversionStatus, ExtensionSourceDTO serviceSource) {
    /** 自定义资源查询条件。 */
    public record Query(String clusterId, String crdName, String namespace, String name, String continueToken) {}
    /** 自定义资源实例视图。 */
    public record Instance(String name, String namespace, String createdAt, String owner) {}
    /** 自定义资源实例的分页结果。 */
    public record Page(List<Instance> items, String continueToken, Long remaining) {}
}
