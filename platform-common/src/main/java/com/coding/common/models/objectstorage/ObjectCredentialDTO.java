package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 一组 S3 凭据。secretKey 不落库，只在按需读取时出现在响应里。 */
@Schema(description = "S3 访问凭据")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectCredentialDTO {
    @Schema(description = "访问密钥标识")
    private String accessKey;
    @Schema(description = "对象存储访问密钥")
    private String secretKey;
}
