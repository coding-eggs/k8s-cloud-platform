package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 用户 id 请求。 */
@Data
@Schema(description = "用户id请求")
public class UserKeyRequest {

    @Schema(description = "用户id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String id;
}
