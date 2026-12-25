package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** collector 的 ServiceMonitor 下发参数（OTel 批次一）。 */
@Schema(description = "OpenTelemetry 采集器的 ServiceMonitor 配置请求")
@Data
public class OtelServiceMonitorRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    /** collector 所在命名空间（monitor） */
    @Schema(description = "collector 所在命名空间（monitor）")
    private String namespace;
}
