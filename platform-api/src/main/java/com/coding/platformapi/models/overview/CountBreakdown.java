package com.coding.platformapi.models.overview;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;

/**
 * 数量卡的数据：总数 + 按状态拆分（键序固定，值为 0 的键也保留，前端按需隐藏）。
 *
 * @param total 对象总数
 * @param byStatus 各状态的对象数
 */
@Schema(description = "对象总数与各状态的数量分布")
public record CountBreakdown(
        @Schema(description = "对象总数") long total,
        @Schema(description = "各状态的对象数") Map<String, Long> byStatus) {
}
