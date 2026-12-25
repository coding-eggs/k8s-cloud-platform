package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 节点 Condition（status.conditions[]）。 */
@Schema(description = "节点的单个状态条件及其更新时间")
@Data
public class NodeConditionDTO {
    /** Ready / MemoryPressure / DiskPressure / PIDPressure / NetworkUnavailable ... */
    @Schema(description = "类型（Ready / MemoryPressure / DiskPressure / PIDPressure / NetworkUnavailable ...）")
    private String type;
    /** True / False / Unknown */
    @Schema(description = "状态（True / False / Unknown）")
    private String status;
    @Schema(description = "原因说明")
    private String reason;
    @Schema(description = "节点状态说明")
    private String message;
    @Schema(description = "最近一次心跳时间")
    private String lastHeartbeatTime;
    @Schema(description = "最近一次状态转换时间")
    private String lastTransitionTime;
}
