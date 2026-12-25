package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 节点健康合计（概览首屏那一行「x / y Ready」）。
 * <p>{@code notReady} 含 Ready=Unknown 与条件缺失的节点（见 {@link NodeHealthDTO#isReady()}）——
 * 「不是 Ready」就是「不可调度」，不细分。
 */
@Schema(description = "集群节点就绪情况汇总")
@Data
public class NodeSummaryDTO {

    @Schema(description = "节点总数")
    private int total;
    @Schema(description = "就绪节点数")
    private int ready;
    @Schema(description = "未就绪节点数")
    private int notReady;
}
