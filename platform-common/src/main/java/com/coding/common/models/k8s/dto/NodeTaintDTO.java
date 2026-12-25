package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 节点 Taint（spec.taints[]）。 */
@Schema(description = "节点污点的键、值与作用方式")
@Data
public class NodeTaintDTO {
    @Schema(description = "污点键")
    private String key;
    @Schema(description = "污点值")
    private String value;
    /** NoSchedule / PreferNoSchedule / NoExecute */
    @Schema(description = "污点作用方式（NoSchedule / PreferNoSchedule / NoExecute）")
    private String effect;
}
