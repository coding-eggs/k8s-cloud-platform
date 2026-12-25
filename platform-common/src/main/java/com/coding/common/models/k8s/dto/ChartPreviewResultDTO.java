package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 渲染预览：清单 + 对象列表 + 检查结果。 */
@Schema(description = "Helm Chart 渲染清单、资源对象与检查结果")
@Data
public class ChartPreviewResultDTO {
    @Schema(description = "资源清单")
    private String manifest;
    @Schema(description = "预览生成的资源对象")
    private List<ChartObjectDTO> objects;
    @Schema(description = "违规项列表")
    private List<ChartViolationDTO> violations;
}
