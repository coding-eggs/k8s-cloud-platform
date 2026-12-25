package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 设置桶容量上限（SeaweedFS 的 S3 扩展 {@code PUT /{bucket}?seaweedfs-quota}）。
 *
 * <p>{@code quotaBytes <= 0} = 清除配额。真正的强制执行在 SeaweedFS：
 * 超限后桶被标 readOnly，写入返回 403（删除仍允许）。
 */
@Schema(description = "存储桶容量上限设置请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectBucketQuotaRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "服务地址")
    private String endpoint;
    @Schema(description = "存储桶名称")
    private String bucket;
    @Schema(description = "存储桶容量上限（字节）")
    private Long quotaBytes;
}
