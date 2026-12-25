package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Date;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 凭据列表项：只给 accessKey（secretKey 不落库）。 */
@Schema(description = "对象存储凭据列表项")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageCredentialView {
    @Schema(description = "凭据标识")
    private String id;
    @Schema(description = "存储桶标识")
    private String bucketId;
    @Schema(description = "访问身份名称")
    private String identityName;
    @Schema(description = "访问密钥标识")
    private String accessKey;
    @Schema(description = "凭据状态")
    private String status;
    @Schema(description = "创建人")
    private String createdBy;
    @Schema(description = "创建时间")
    private Date createdAt;
}
