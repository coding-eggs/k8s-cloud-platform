package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 某条 Telemetry 的当前状态（waypoint 编辑页回填用）。 */
@Schema(description = "服务网格遥测资源的当前状态")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OtelTelemetryStateDTO {
    @Schema(description = "是否启用")
    private boolean enabled;
    /** 已启用时的采样率；未启用 → null */
    @Schema(description = "已启用时的采样率；未启用 → null")
    private Integer samplingPercentage;
}
