package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** chart 元信息：digest + 默认 values（上架与表单初始值用）。 */
@Schema(description = "Helm Chart 摘要与默认配置值")
@Data
public class ChartInspectResultDTO {
    @Schema(description = "Chart 摘要")
    private String digest;
    @Schema(description = "Chart 默认配置值")
    private String defaultValues;
}
