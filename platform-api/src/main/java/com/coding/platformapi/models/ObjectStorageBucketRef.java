package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 按台账 id 定位一个桶（删除 / 建凭据 / 浏览对象都走它）。 */
@Schema(description = "按记录标识定位的存储桶")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageBucketRef {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "存储桶标识")
    private String bucketId;
}
