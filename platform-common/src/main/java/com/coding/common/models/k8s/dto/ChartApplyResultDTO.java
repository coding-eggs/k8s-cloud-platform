package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 安装结果；violations 是**装后复核**（helm get manifest）的结果。 */
@Schema(description = "Helm Chart 安装结果与静态检查信息")
@Data
public class ChartApplyResultDTO {
    @Schema(description = "应用是否成功")
    private boolean success;
    @Schema(description = "操作结果说明")
    private String message;
    @Schema(description = "执行日志末尾内容")
    private String logTail;
    @Schema(description = "违规项列表")
    private List<ChartViolationDTO> violations;
}
