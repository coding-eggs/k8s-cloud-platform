package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * platform-api → k8s-server：读一个应用在本命名空间里的 Kubernetes 事件。
 *
 * <p>归属口径是平台标签 {@code platform.coding/app=<appId>}：工作负载、Pod、Service 都带它，
 * 再按「工作负载名 + '-'」的前缀把 Deployment 建出来的 ReplicaSet 一并收进来。
 */
@Schema(description = "应用在集群中的事件查询条件")
@Data
public class AppEventsRequestDTO {
    @Schema(description = "是否只查询警告事件")
    private Boolean warningsOnly;

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 平台应用 id（{@code platform.coding/app} 标签的值） */
    @Schema(description = "平台应用 id（platform.coding/app 标签的值）")
    private String appId;

    /** 返回条数上限；空 = 200（服务端再夹到 1~500） */
    @Schema(description = "返回条数上限；空 = 200（服务端再夹到 1~500）")
    private Integer limit;
}
