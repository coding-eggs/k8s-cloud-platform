package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * HPA 扩缩容行为（对应 autoscaling/v2 HorizontalPodAutoscalerBehavior，v1 无此字段）
 */
@Schema(description = "水平自动扩缩容的扩容和缩容行为配置")
@Data
public class HpaBehaviorDTO {

    /** 扩容规则 */
    @Schema(description = "扩容规则")
    private HpaScalingRulesDTO scaleUp;

    /** 缩容规则 */
    @Schema(description = "缩容规则")
    private HpaScalingRulesDTO scaleDown;

}
