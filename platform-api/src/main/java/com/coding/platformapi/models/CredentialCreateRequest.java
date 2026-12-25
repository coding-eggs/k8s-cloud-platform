package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 新建凭据。用户名和密钥的要求取决于认证方式。 */
@Schema(description = "新建连接凭据的请求")
@Data
public class CredentialCreateRequest {

    @Schema(description = "凭据名称")
    private String name;

    /** 凭据类型，允许值由 CredentialService 校验 */
    @Schema(description = "凭据类型，支持 GIT、HARBOR 和 DOCKERHUB")
    private String type;

    @Schema(description = "服务地址")
    private String endpoint;

    /** 与凭据类型匹配的认证方式。 */
    @Schema(description = "认证方式，允许值由凭据类型决定")
    private String authType;

    @Schema(description = "用户名")
    private String username;

    @Schema(description = "密码或令牌明文。**只在这一次请求里存在**，落库即加密，此后永不回显")
    private String secret;

    @Schema(description = "描述信息")
    private String description;

    @Schema(description = "缺省 true")
    private Boolean enabled;

    @Schema(description = "是否允许在流水线里使用这条连接。缺省 false（**默认关**，逐条显式授权）")
    private Boolean usableByPipelines;
}
