package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 读取一组凭据（AK/SK）—— 只给 platform-api 在校验权限后取用。 */
@Schema(description = "读取指定对象存储凭据的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectCredentialGetRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "Secret 名称")
    private String secretName;
}
