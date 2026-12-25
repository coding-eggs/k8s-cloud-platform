package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 图或渲染阶段的校验结果。ERROR 阻断部署，WARN 只提示。 */
@Schema(description = "应用拓扑校验或清单渲染中发现的问题")
@Data
public class AppProblemDTO {

    @Schema(description = "严重级别")
    private String severity;

    @Schema(description = "问题所在节点键")
    private String nodeKey;

    @Schema(description = "问题说明")
    private String message;

    /** 构造错误级别的问题记录并关联所属节点。 */
    public static AppProblemDTO error(String nodeKey, String message) {
        AppProblemDTO p = new AppProblemDTO();
        p.setSeverity("ERROR");
        p.setNodeKey(nodeKey);
        p.setMessage(message);
        return p;
    }
}
