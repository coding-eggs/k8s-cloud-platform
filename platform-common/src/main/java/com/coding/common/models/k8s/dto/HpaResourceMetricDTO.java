package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * HPA Resource 指标（对应 autoscaling/v2 ResourceMetricSource：整 Pod 的 cpu/memory 等）
 */
@Schema(description = "水平自动扩缩容使用的资源指标")
@Data
public class HpaResourceMetricDTO {

    /** 资源名，如 cpu / memory */
    @Schema(description = "资源名，如 cpu / memory")
    private String name;

    /** 目标 */
    @Schema(description = "目标")
    private HpaMetricTargetDTO target;

}
