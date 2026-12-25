package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 修改已有桶的容量上限（仅管理员）。
 *
 * <p>{@code quotaBytes} 为 null 或 &lt;= 0 表示**清除上限**（不限）。
 */
@Schema(description = "存储桶容量上限设置")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageBucketQuota {
    @Schema(description = "存储桶标识")
    private String bucketId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "存储桶容量上限（字节）")
    private Long quotaBytes;
}
