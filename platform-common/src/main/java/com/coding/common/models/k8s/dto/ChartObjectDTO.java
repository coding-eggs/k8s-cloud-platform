package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 渲染结果里的一个对象（只读展示）。 */
@Schema(description = "Helm Chart 渲染出的单个资源对象")
@Data
public class ChartObjectDTO {
    @Schema(description = "API 版本")
    private String apiVersion;
    @Schema(description = "资源类型")
    private String kind;
    @Schema(description = "资源名称")
    private String name;
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "资源作用域")
    private String scope;
}
