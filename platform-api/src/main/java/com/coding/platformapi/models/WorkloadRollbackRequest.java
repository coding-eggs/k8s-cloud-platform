package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**回滚请求体（列表页操作列「回滚」→ 选定历史版本）。 */
@Data
@Schema(description = "工作负载回滚请求")
public class WorkloadRollbackRequest {

    @Schema(description = "租户标识，平台身份代管时可省略")
    private String tenantId;

    @Schema(description = "目标集群标识", requiredMode = Schema.RequiredMode.REQUIRED)
    private String clusterId;

    @Schema(description = "命名空间", requiredMode = Schema.RequiredMode.REQUIRED)
    private String namespace;

    @Schema(description = "与查询历史时一致的工作负载类型，deployment、statefulset 或 daemonset",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String kind;

    @Schema(description = "查询历史时选定的工作负载 UID，同名重建后需要重新选择", requiredMode = Schema.RequiredMode.REQUIRED)
    private String uid;

    @Schema(description = "目标版本号（来自 /revisions）", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long revision;
}
