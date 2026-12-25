package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /chart/preview} 的请求体。 */
@Schema(description = "Helm Chart 渲染预览请求")
@Data
public class ChartPreviewRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "命名空间名称")
    private String namespace;
    /** true = 租户路径（集群级对象/hook/未知 kind 阻断） */
    @Schema(description = "true = 租户路径（集群级对象/hook/未知 kind 阻断）")
    private boolean strict;
    @Schema(description = "待预览的 Chart 引用")
    private ChartRefDTO chart;
    @Schema(description = "Chart 配置值")
    private String values;
}
