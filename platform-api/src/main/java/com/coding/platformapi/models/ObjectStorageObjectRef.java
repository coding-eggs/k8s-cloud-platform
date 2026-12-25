package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 定位一个对象（详情 / 下载）。 */
@Schema(description = "存储桶内的对象引用")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageObjectRef {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "存储桶标识")
    private String bucketId;
    @Schema(description = "对象键")
    private String key;
}
