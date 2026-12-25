package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Date;

/**
 * 发布过程日志的一行；message 可能多行（健康检查逐对象 / 逐 Pod 列出）。
 *
 * @param id 日志记录标识
 * @param stage 执行阶段
 * @param level 日志级别
 * @param message 日志内容
 * @param createdAt 创建时间
 */
@Schema(description = "应用发布执行过程中的单条日志")
public record AppExecutionLogView(
        @Schema(description = "日志记录标识") Long id,
        @Schema(description = "执行阶段") String stage,
        @Schema(description = "日志级别") String level,
        @Schema(description = "日志内容") String message,
        @Schema(description = "创建时间") Date createdAt) {
}
