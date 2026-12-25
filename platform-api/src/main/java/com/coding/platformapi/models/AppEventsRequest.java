package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 应用事件查询（/application/events）。 */
@Schema(description = "应用事件查询条件")
@Data
public class AppEventsRequest {

    @Schema(description = "应用标识")
    private String appId;

    @Schema(description = "租户标识")
    private String tenantId;

    /** 返回条数上限；空 = 200（k8s-server 再夹到 1~500） */
    @Schema(description = "返回条数上限；空 = 200（k8s-server 再夹到 1~500）")
    private Integer limit;

    /** true = 只要 Warning；由服务端在映射完 serviceKey 之后过滤 */
    @Schema(description = "true = 只要 Warning；由服务端在映射完 serviceKey 之后过滤")
    private Boolean warningsOnly;
}
