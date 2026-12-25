package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 吊销凭据：从 S3 配置里删 identity、删除对应 Secret，再滚动 S3 网关。 */
@Schema(description = "对象存储凭据吊销请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectCredentialRevokeRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "服务地址")
    private String endpoint;
    @Schema(description = "待撤销凭据的身份名称")
    private String identityName;
    @Schema(description = "Secret 名称")
    private String secretName;
}
