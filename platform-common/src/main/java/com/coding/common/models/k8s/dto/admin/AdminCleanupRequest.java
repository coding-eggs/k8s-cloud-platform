package com.coding.common.models.k8s.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 回收完成后清理租户 SA 和连接缓存。 */
@Data
@Schema(description = "回收完成后清理租户 SA 和连接缓存")
public class AdminCleanupRequest {

    @Schema(description = "租户id（用于清 k8s-server 侧租户 client 缓存；调用方可能已软删租户行，故显式传递）",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String tenantId;

    @Schema(description = "租户 SA 裸名", requiredMode = Schema.RequiredMode.REQUIRED)
    private String serviceAccount;

    @Schema(description = "需删除 SA 的集群id列表")
    private List<String> saClusterIds;

}
