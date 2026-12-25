package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Date;

/**
 * 发布执行的进度。
 *
 * @param id 执行记录标识
 * @param appId 应用标识
 * @param releaseNo 关联发布版本号
 * @param status 执行状态
 * @param stage 执行阶段
 * @param message 执行结果说明
 * @param startedBy 发起人
 * @param startedAt 开始时间
 * @param finishedAt 结束时间
 * @param releaseType 发布类型
 */
@Schema(description = "应用发布的执行阶段、状态与时间信息")
public record AppExecutionView(
        @Schema(description = "执行记录标识") Long id,
        @Schema(description = "应用标识") String appId,
        @Schema(description = "关联发布版本号") Integer releaseNo,
        @Schema(description = "执行状态") String status,
        @Schema(description = "执行阶段") String stage,
        @Schema(description = "执行结果说明") String message,
        @Schema(description = "发起人") String startedBy,
        @Schema(description = "开始时间") Date startedAt,
        @Schema(description = "结束时间") Date finishedAt,
                               /** 所属发布的类型：NORMAL / ROLLBACK / OFFLINE */
                               @Schema(description = "发布类型") String releaseType) {
}
