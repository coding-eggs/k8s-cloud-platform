package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 查询组件操作：按 id，或按 (clusterId, componentCode) 取最近一条。 */
@Schema(description = "集群组件操作记录查询条件")
@Data
public class ComponentOperationQuery {
    @Schema(description = "操作 id（优先）")
    private Long operationId;
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "组件编码")
    private String componentCode;
}
