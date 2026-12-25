package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** {@code POST /workload-probes} 的请求体。clusterId 在 body 里而不是 query —— 与既有派生查询同形。 */
@Schema(description = "工作负载探测请求")
@Data
public class WorkloadProbeRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "待探测的工作负载")
    private List<WorkloadProbeTargetDTO> targets;
}
