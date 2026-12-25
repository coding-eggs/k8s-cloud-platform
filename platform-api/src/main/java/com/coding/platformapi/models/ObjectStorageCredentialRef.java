package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 定位一组凭据（查看 / 吊销）。 */
@Schema(description = "待查看或吊销的对象存储凭据引用")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageCredentialRef {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "凭据标识")
    private String credentialId;
}
