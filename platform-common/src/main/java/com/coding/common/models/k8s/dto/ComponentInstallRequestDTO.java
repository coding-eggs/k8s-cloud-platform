package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** {@code POST /components/apply} 的请求体。 */
@Schema(description = "集群组件安装请求及关联的 Helm 发布")
@Data
public class ComponentInstallRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "组件编码")
    private String componentCode;
    /** INSTALL / UPGRADE（只用于记录与日志，执行路径相同） */
    @Schema(description = "INSTALL / UPGRADE（只用于记录与日志，执行路径相同）")
    private String action;
    @Schema(description = "计划安装的 Helm 发布列表")
    private List<ReleaseInstallSpecDTO> releases;
}
