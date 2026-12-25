package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/** 应用的图定义（真相源）。画布只是它的可视化编辑器。 */
@Schema(description = "应用拓扑中的节点与依赖关系")
@Data
public class AppSpecDTO {

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 应用级设置（默认资源等），v1 可空。 */
    @Schema(description = "应用级设置（默认资源等），v1 可空")
    private Map<String, Object> settings;

    @Schema(description = "应用节点列表")
    private List<AppNodeDTO> nodes;

    @Schema(description = "节点间的连接关系")
    private List<AppEdgeDTO> edges;
}
