package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 平台管理员代管态下显式指定租户的请求体（token 带 tenantInfo 时该值被忽略）。 */
@Schema(description = "平台管理员代管时指定的目标租户")
@Data
public class TenantRefRequest {
    @Schema(description = "租户标识")
    private String tenantId;
}
