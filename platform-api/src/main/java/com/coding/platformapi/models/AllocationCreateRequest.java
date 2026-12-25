package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 命名空间分配请求。 */
@Data
@Schema(description = "命名空间分配请求")
public class AllocationCreateRequest {

    @Schema(description = "租户id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String tenantId;

    @Schema(description = "集群id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String clusterId;

    @Schema(description = "命名空间名（不存在时自动创建）", requiredMode = Schema.RequiredMode.REQUIRED, example = "milvus")
    private String namespace;

    @Schema(description = "RBAC 模板id，缺省使用内置模板")
    private String roleTemplateId;
    @Schema(description = "到期时间")
    private Long expiresAt;
    @Schema(description = "待核对的命名空间 UID")
    private String expectedUid;
    @Schema(description = "分配确认信息")
    private String confirmation;
}
