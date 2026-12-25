package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** ClusterRole 查询/删除请求参数。 */
@Data
@Schema(description = "ClusterRole 查询/删除请求参数")
public class ClusterRoleKeyDTO {

    @Schema(description = "集群 ID", requiredMode = Schema.RequiredMode.REQUIRED, example = "cluster-001")
    private String clusterId;

    @Schema(description = "租户 ID", requiredMode = Schema.RequiredMode.REQUIRED, example = "tenant-001")
    private String tenantId;

    @Schema(description = "ClusterRole 名称", requiredMode = Schema.RequiredMode.REQUIRED, example = "admin")
    private String name;

}