package com.coding.platformapi.trace;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Tempo /api/search 的一条结果。 */
@Schema(description = "链路检索结果摘要")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TraceSummaryDTO {
    @Schema(description = "链路追踪标识")
    private String traceId;
    @Schema(description = "根跨度所属服务")
    private String rootService;
    @Schema(description = "根跨度名称")
    private String rootName;
    @Schema(description = "开始时间戳（纳秒）")
    private String startTimeUnixNano;
    @Schema(description = "耗时（毫秒）")
    private Long durationMs;
    /** 这条 trace 涉及的服务数（Tempo serviceStats 的条目数） */
    @Schema(description = "这条 trace 涉及的服务数（Tempo serviceStats 的条目数）")
    private Integer serviceCount;
    /** span 总数（Tempo serviceStats 里各服务 spanCount 之和） */
    @Schema(description = "span 总数（Tempo serviceStats 里各服务 spanCount 之和）")
    private Integer spanCount;
}
