package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/**
 * 审计列表请求体：筛选 + 游标分页。
 *
 * <p>游标 = 上一页最后一条的 {@code (occurredAt, id)}；首页两个游标字段留空。
 * 用游标而非 offset：审计表持续追加，offset 翻页会漏读/重读。
 */
@Schema(description = "审计记录筛选条件与分页游标")
@Data
public class AuditQueryRequest {
    @Schema(description = "访问模式")
    private String accessMode;
    @Schema(description = "请求标识")
    private String requestId;
    @Schema(description = "执行记录标识")
    private String executionId;


    @Schema(description = "审计查询起始时间")
    private Date from;

    /** 开区间上界：只取 occurredAt &lt; to 的记录 */
    @Schema(description = "开区间上界：只取 occurredAt < to 的记录")
    private Date to;

    @Schema(description = "操作人用户名")
    private String actorUsername;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** SUCCESS / FAILED / DENIED */
    @Schema(description = "操作结果（SUCCESS / FAILED / DENIED）")
    private String result;

    /** 动作码，或 DENIED 记录里的权限码 */
    @Schema(description = "动作码，或 DENIED 记录里的权限码")
    private String action;

    /** 首页留空 */
    @Schema(description = "首页留空")
    private Date cursorOccurredAt;

    /** 首页留空 */
    @Schema(description = "首页留空")
    private Long cursorId;

    /** 单页条数；服务端钳制在 [1,200]，默认 50 */
    @Schema(description = "单页条数；服务端钳制在 [1,200]，默认 50")
    private Integer limit;
}
