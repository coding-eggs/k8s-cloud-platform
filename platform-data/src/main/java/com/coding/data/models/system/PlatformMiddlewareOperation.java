package com.coding.data.models.system;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/** 中间件实例的一次操作（表 platform_middleware_operation）。只追加与更新状态，不删除。 */
@Schema(description = "中间件实例操作记录")
@Data
public class PlatformMiddlewareOperation {

    @Schema(description = "中间件操作记录标识")
    private Long id;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "实例标识")
    private String instanceId;

    /** CREATE / DELETE / SCALE / UPGRADE */
    @Schema(description = "操作类型（CREATE / DELETE / SCALE / UPGRADE）")
    private String action;

    /** PENDING / RUNNING / SUCCESS / FAILED / UNKNOWN */
    @Schema(description = "状态（PENDING / RUNNING / SUCCESS / FAILED / UNKNOWN）")
    private String status;

    @Schema(description = "操作结果说明")
    private String message;

    @Schema(description = "日志末尾内容")
    private String logTail;

    @Schema(description = "操作人")
    private String operator;

    @Schema(description = "开始时间")
    private Date startedAt;

    @Schema(description = "结束时间")
    private Date finishedAt;
}
