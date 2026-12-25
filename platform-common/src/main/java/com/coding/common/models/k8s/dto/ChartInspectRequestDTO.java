package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /chart/inspect} 的请求体。 */
@Schema(description = "Helm Chart 元信息查询请求")
@Data
public class ChartInspectRequestDTO {
    @Schema(description = "待检查的 Chart 引用")
    private ChartRefDTO chart;
}
