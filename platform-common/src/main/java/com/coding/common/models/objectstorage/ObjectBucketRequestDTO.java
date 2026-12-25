package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 建桶 / 删桶。endpoint 由 platform-api 从组件快照带下来（k8s-server 不猜集群内地址）。 */
@Schema(description = "创建或删除存储桶的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectBucketRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    /** S3 网关地址（默认 http://seaweedfs-s3.platform-storage:8333；业务集群可填暴露后的地址） */
    @Schema(description = "访问存储桶的 S3 网关地址")
    private String endpoint;
    @Schema(description = "存储桶名称")
    private String bucket;
}
