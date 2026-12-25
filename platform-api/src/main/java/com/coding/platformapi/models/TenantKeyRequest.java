package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 租户 id 请求。 */
@Data
@Schema(description = "租户id请求")
public class TenantKeyRequest {

    @Schema(description = "租户id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String id;
}
