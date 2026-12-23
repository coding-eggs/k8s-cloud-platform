package com.coding.common.models.middleware;

import lombok.Data;

/** Operator 安装状态（k8s-server 判定，api 落库并展示）。 */
@Data
public class MiddlewareOperatorStatusDTO {

    private String code;

    private MiddlewareOperatorResources operatorResources;

    /** 仅平台对应的 Helm 发布存在时视为已安装 */
    private boolean installed;

    /** 安装或升级验收，要求 CRD 齐全且所有工作负载副本就绪。 */
    private boolean ready;

    /** 业务可用，每个必要工作负载至少有一个就绪副本。 */
    private boolean available;

    /** 兼容旧版服务及短期缓存中只有 ready 的记录。 */
    public boolean isAvailable() {
        return ready || available;
    }

    /** 平台要装的 chart 版本（目录里钉死的那个） */
    private String chartVersion;

    /** 集群里实际在跑的那个 chart 版本（取自工作负载的 helm.sh/chart 标签；读不到为 null） */
    private String installedChartVersion;

    /** 已安装且版本与目录不一致 = 有升级可做 */
    private boolean upgradeAvailable;

    private String message;
}
