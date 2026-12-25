package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/** Istio 组件表单输入。PEM 仅供本次安装使用，不回显、不写入快照或 Helm values。 */
@Schema(description = "Istio 网关的 HTTPS 证书安装参数")
@Data
@NoArgsConstructor
@AllArgsConstructor
@ToString(onlyExplicitlyIncluded = true)
public class IstioHttpsInstallRequest {
    @Schema(description = "主机名")
    private String hostname;
    @Schema(description = "Secret 名称")
    private String secretName;

    @Schema(description = "PEM 格式的 TLS 证书")
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String tlsCert;

    @Schema(description = "PEM 格式的 TLS 私钥")
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String tlsKey;
}
