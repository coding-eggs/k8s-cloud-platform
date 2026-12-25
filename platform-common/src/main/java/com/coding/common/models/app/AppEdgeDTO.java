package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 图上的一条边，语义固定为「from 使用 to」：平台据此注入连接信息并推断部署顺序。 */
@Schema(description = "应用节点间的依赖关系，起点使用终点提供的服务")
@Data
public class AppEdgeDTO {

    @Schema(description = "关系起点节点键")
    private String from;

    @Schema(description = "关系终点节点键")
    private String to;
}
