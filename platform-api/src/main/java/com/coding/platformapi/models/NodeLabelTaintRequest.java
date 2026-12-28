package com.coding.platformapi.models;

import com.coding.common.models.k8s.dto.NodeTaintDTO;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**节点标签 + Taint 整体替换请求体（平台侧请求模型，不下发 DTO、不入库）。 */
@Data
@Schema(description = "节点标签 + Taint 更新请求")
public class NodeLabelTaintRequest {

    @Schema(description = "节点标签，按字段整体替换。省略或传 null 保持原值，空对象清空标签")
    private Map<String, String> labels;

    @Schema(description = "节点污点，按字段整体替换。省略或传 null 保持原值，空数组清空污点")
    private List<NodeTaintDTO> taints;
}
