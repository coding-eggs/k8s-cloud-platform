package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * HPA ContainerResource 指标（对应 autoscaling/v2 ContainerResourceMetricSource：指定容器的 cpu/memory）
 */
@Schema(description = "水平自动扩缩容使用的容器资源指标")
@Data
public class HpaContainerResourceMetricDTO {

    /** 容器名 */
    @Schema(description = "容器名")
    private String container;

    /** 资源名，如 cpu / memory */
    @Schema(description = "资源名，如 cpu / memory")
    private String name;

    /** 目标 */
    @Schema(description = "目标")
    private HpaMetricTargetDTO target;

}
