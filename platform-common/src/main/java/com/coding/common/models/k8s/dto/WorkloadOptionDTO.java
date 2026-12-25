package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 工作负载下拉候选项：Deployment / StatefulSet 的 namespace + kind + name */
@Schema(description = "可供选择的工作负载")
@Data
public class WorkloadOptionDTO {

    @Schema(description = "命名空间名称")
    private String namespace;

    /** Deployment / StatefulSet */
    @Schema(description = "资源类型（Deployment / StatefulSet）")
    private String kind;

    @Schema(description = "工作负载名称")
    private String name;

}
