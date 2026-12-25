package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 一条静态检查结果：BLOCK 阻断安装，WARN 只提示。 */
@Schema(description = "Helm Chart 静态检查发现的问题及严重程度")
@Data
public class ChartViolationDTO {
    @Schema(description = "严重级别")
    private String severity;
    @Schema(description = "违规类型")
    private String type;
    @Schema(description = "违规涉及的对象")
    private String object;
    @Schema(description = "违规说明")
    private String message;
}
