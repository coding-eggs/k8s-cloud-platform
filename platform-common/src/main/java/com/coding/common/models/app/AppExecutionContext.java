package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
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
@Schema(description = "应用执行时使用的租户、集群与命名空间分配身份")
public record AppExecutionContext(
        @Schema(description = "应用标识") String appId,
        @Schema(description = "租户标识") String tenantId,
        @Schema(description = "集群标识") String clusterId,
        @Schema(description = "命名空间名称") String namespace,
        @Schema(description = "命名空间分配记录标识") String allocationId,
        @Schema(description = "命名空间 UID") String namespaceUid) {
    /** 从已有身份信息构建应用执行上下文。 */
    public static AppExecutionContext from(PlatformApplication app) {
        return new AppExecutionContext(app.getId(), app.getTenantId(), app.getClusterId(),
                app.getNamespace(), app.getAllocationId(), app.getNamespaceUid());
    }
}
