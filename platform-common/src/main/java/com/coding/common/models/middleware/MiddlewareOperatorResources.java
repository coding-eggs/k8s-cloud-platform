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
    /** Helm 发布的探测结果，与 Operator 的工作负载就绪状态分开判断。 */
    public enum ReleaseState {
        /** Helm 已成功返回发布清单。工作负载是否就绪还需单独检查。 */
        PRESENT,
        /** Helm 明确返回发布不存在，可据此判断是否有残留资源。 */
        MISSING,
        /** 未能确认发布是否存在，例如查询超时或访问被拒。不能据此判定尚未安装。 */
        UNKNOWN
    }
}
