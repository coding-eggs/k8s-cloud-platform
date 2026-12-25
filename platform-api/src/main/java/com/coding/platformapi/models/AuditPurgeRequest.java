package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/**
 * 按时间范围删除审计日志：闭开区间 {@code [from, to)}。
 */
@Schema(description = "按时间范围清理审计日志的请求")
@Data
public class AuditPurgeRequest {

    @Schema(description = "清理起始时间，包含该时刻")
    private Date from;

    /** 开区间上界：只删 occurredAt &lt; to 的记录 */
    @Schema(description = "开区间上界：只删 occurredAt < to 的记录")
    private Date to;
}
