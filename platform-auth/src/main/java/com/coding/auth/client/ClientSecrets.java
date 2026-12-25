package com.coding.auth.client;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 本次新生成的明文密钥（其余为 null）。只出现在创建 / 重置 / 改形态的响应里一次，平台不再保存明文 */
@Schema(description = "本次操作新生成的客户端密钥")
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ClientSecrets {

    @Schema(description = "客户端认证密钥")
    private String clientSecret;
    @Schema(description = "JWS 签名密钥")
    private String jwsSecret;
    @Schema(description = "JWE 加密密钥")
    private String jweSecret;

    /** 创建和更新客户端时用它判断是否返回密钥对象。三项均为 null 时省略密钥内容。 */
    @JsonIgnore
    public boolean isEmpty() {
        return clientSecret == null && jwsSecret == null && jweSecret == null;
    }
}
