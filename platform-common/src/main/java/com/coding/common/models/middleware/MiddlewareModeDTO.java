package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 中间件的一种实例形态（目录展示用）。 */
@Schema(description = "中间件可选的部署模式与副本要求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MiddlewareModeDTO {

    @Schema(description = "部署模式标识")
    private String mode;

    @Schema(description = "模式显示名称")
    private String label;

    @Schema(description = "最少副本数")
    private int minReplicas;

    /** 非空 = 该形态节点数固定，表单只读（单节点/单实例形态） */
    @Schema(description = "非空 = 该形态节点数固定，表单只读（单节点/单实例形态）")
    private Integer fixedReplicas;

    /** 节点数在该形态下的含义（主分片数 / 数据节点数 / Broker 数 ...） */
    @Schema(description = "节点数在该形态下的含义（主分片数 / 数据节点数 / Broker 数 ...）")
    private String replicasLabel;

    @Schema(description = "模式说明")
    private String help;
}
