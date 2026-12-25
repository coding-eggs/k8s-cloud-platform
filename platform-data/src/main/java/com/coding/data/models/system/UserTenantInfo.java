package com.coding.data.models.system;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 表示用户关联的租户信息。 */
@Schema(description = "用户关联的租户与服务账号信息")
@Data
public class UserTenantInfo {

    @Schema(description = "用户标识")
    private String userId;

    @Schema(description = "租户标识")
    private String tenantId;

    @Schema(description = "租户名称")
    private String tenantName;

    @Schema(description = "服务账号")
    private String serviceAccount;

}
