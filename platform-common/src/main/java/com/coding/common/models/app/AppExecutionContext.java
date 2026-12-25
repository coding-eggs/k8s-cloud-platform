package com.coding.common.models.app;

import com.coding.data.models.system.PlatformApplication;

/**
 * 从应用持久化的分配身份构造。续跑和回滚不得按空间名称重新绑定。
 *
 * @param appId 应用标识
 * @param tenantId 租户标识
 * @param clusterId 集群标识
 * @param namespace 命名空间名称
 * @param allocationId 命名空间分配记录标识
 * @param namespaceUid 命名空间 UID
 */
public record AppExecutionContext(String appId, String tenantId, String clusterId, String namespace,
                                  String allocationId, String namespaceUid) {
    /** 从已有身份信息构建应用执行上下文。 */
    public static AppExecutionContext from(PlatformApplication app) {
        return new AppExecutionContext(app.getId(), app.getTenantId(), app.getClusterId(),
                app.getNamespace(), app.getAllocationId(), app.getNamespaceUid());
    }
}
