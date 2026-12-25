package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 批量查桶的当前用量（页面一次要显示一屏桶的大小）。 */
@Schema(description = "批量查询存储桶用量的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageStatsQuery {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "需要统计的存储桶")
    private List<String> buckets;
}
