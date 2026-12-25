package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import lombok.Data;

/**
 * HPA 扩缩容行为规则（对应 autoscaling/v2 HPAScalingRules，behavior.scaleUp / scaleDown）
 */
@Schema(description = "水平自动扩缩容的行为规则")
@Data
public class HpaScalingRulesDTO {

    /** 稳定期（秒）：窗口内的中间状态不计入决策 */
    @Schema(description = "稳定期（秒）：窗口内的中间状态不计入决策")
    private Integer stabilizationWindowSeconds;

    /** Max / Min / Disabled：多条 policy 结果如何取舍 */
    @Schema(description = "Max / Min / Disabled：多条 policy 结果如何取舍")
    private String selectPolicy;

    /** 速率策略列表 */
    @Schema(description = "速率策略列表")
    private List<HpaScalingPolicyDTO> policies;

}
