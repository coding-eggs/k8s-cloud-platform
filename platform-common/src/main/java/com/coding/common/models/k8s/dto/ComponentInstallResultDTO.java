package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** {@code POST /components/apply} 的响应。逐 release 回报，整体成功 = 全部 SUCCESS。 */
@Schema(description = "组件操作结果与各 Helm 发布状态")
@Data
public class ComponentInstallResultDTO {
    @Schema(description = "组件操作是否全部成功")
    private boolean success;
    @Schema(description = "操作结果及清理提示")
    private String message;
    @Schema(description = "各 Helm 发布的处理结果")
    private List<ReleaseStatusDTO> releases;

    /** 单个 Helm 发布对应的操作结果。 */
    @Schema(description = "单个 Helm 发布的操作结果")
    @Data
    public static class ReleaseStatusDTO {
        @Schema(description = "Helm 发布名称")
        private String releaseName;
        @Schema(description = "Chart 版本")
        private String chartVersion;
        /** SUCCESS / FAILED / SKIPPED（未执行）/ UNKNOWN（卸载结果未知） */
        @Schema(description = "SUCCESS / FAILED / SKIPPED（未执行）/ UNKNOWN（卸载结果未知）")
        private String status;
        @Schema(description = "发布状态说明")
        private String message;
    }
}
