package com.coding.common.models.middleware;

import java.util.List;

/** 平台预期的 Helm 发布和必需 CRD。目录命中本身不代表资源归属。 */
public record MiddlewareOperatorResources(String releaseNamespace, String releaseName,
                                          List<String> requiredCrds, ReleaseState releaseState) {
    /** 用于判定 Operator 安装情况的发布状态。 */
    public enum ReleaseState { PRESENT, MISSING, UNKNOWN }
}
