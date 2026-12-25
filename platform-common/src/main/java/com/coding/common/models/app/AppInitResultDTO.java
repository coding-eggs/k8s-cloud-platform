package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** k8s-server → platform-api：初始化 Job 的结果（含日志尾，失败时用户能看到原因）。 */
@Schema(description = "中间件初始化任务结果与日志摘要")
@Data
public class AppInitResultDTO {

    @Schema(description = "初始化是否成功")
    private boolean ok;

    @Schema(description = "初始化结果说明")
    private String message;

    @Schema(description = "初始化日志末尾内容")
    private String logTail;
}
