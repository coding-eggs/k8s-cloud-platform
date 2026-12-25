package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /chart/uninstall} 的请求体。 */
@Schema(description = "Helm 发布卸载请求")
@Data
public class ChartUninstallRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "应用标识")
    private String appId;
    @Schema(description = "Helm 发布名称")
    private String releaseName;
    @Schema(description = "命名空间名称")
    private String namespace;
}
