package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 只带 id 的请求（删除）。 */
@Schema(description = "按标识删除凭据的请求")
@Data
public class CredentialIdRequest {

    @Schema(description = "凭据标识")
    private String id;
}
