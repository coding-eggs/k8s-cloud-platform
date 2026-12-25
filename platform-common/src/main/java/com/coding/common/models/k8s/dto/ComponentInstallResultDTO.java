package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** {@code POST /components/apply} 的响应。逐 release 回报，整体成功 = 全部 SUCCESS。 */
@Schema(description = "组件安装结果与各 Helm 发布状态")
@Data
public class ComponentInstallResultDTO {
    @Schema(description = "组件安装是否成功")
    private boolean success;
    @Schema(description = "安装结果说明")
    private String message;
    @Schema(description = "各 Helm 发布的处理结果")
    private List<ReleaseStatusDTO> releases;

    /** 单个 Helm 发布对应的安装结果。 */
    @Schema(description = "单个 Helm 发布的安装结果")
    @Data
    public static class ReleaseStatusDTO {
        @Schema(description = "Helm 发布名称")
        private String releaseName;
        @Schema(description = "Chart 版本")
        private String chartVersion;
        /** SUCCESS / FAILED / SKIPPED (未执行) */
        @Schema(description = "SUCCESS / FAILED / SKIPPED (未执行)")
        private String status;
        @Schema(description = "发布状态说明")
        private String message;
    }
}
