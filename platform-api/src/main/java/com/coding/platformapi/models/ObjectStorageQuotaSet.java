package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 设置某租户在本集群的桶数上限（仅管理员）。 */
@Schema(description = "租户在指定集群的存储桶数量上限设置")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageQuotaSet {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "租户可创建的存储桶数量上限")
    private Integer maxBuckets;
}
