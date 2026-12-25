package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 平台预期的 Helm 发布和必需 CRD。目录命中本身不代表资源归属。
 *
 * @param releaseNamespace Helm 发布命名空间
 * @param releaseName Helm 发布名称
 * @param requiredCrds 所需 CRD 列表
 * @param releaseState Helm 发布状态
 */
@Schema(description = "中间件 Operator 的 Helm 发布信息与所需资源定义")
public record MiddlewareOperatorResources(
        @Schema(description = "Helm 发布命名空间") String releaseNamespace,
        @Schema(description = "Helm 发布名称") String releaseName,
        @Schema(description = "所需 CRD 列表") List<String> requiredCrds,
        @Schema(description = "Helm 发布状态") ReleaseState releaseState) {
    /** 用于判定 Operator 安装情况的发布状态。 */
    public enum ReleaseState { PRESENT, MISSING, UNKNOWN }
}
