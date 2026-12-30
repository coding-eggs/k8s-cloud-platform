package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** {@code POST /components/apply} 的请求体。 */
@Schema(description = "集群组件执行请求及关联的发布")
@Data
public class ComponentInstallRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "组件编码")
    private String componentCode;
    /** API 下发前已补齐动作。外部 GPU 复用只在 API 记账。 */
    @Schema(description = "须显式指定操作。安装与升级使用 INSTALL 或 UPGRADE，EDIT 和 UNINSTALL 仅限已声明相应能力的组件",
            allowableValues = {"INSTALL", "UPGRADE", "EDIT", "UNINSTALL"})
    private String action;
    @Schema(description = "按执行顺序排列的发布列表")
    private List<ReleaseInstallSpecDTO> releases;

    /** 保留原始字符串供协议传输，缺失或未知的动作由执行面按原业务码拒绝。 */
    public ComponentAction actionType() {
        return ComponentAction.fromCode(action);
    }
}
