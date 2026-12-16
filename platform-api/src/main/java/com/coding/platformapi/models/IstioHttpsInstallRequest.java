package com.coding.platformapi.models;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/** Istio 组件表单输入。PEM 仅供本次安装使用，不回显、不写入快照或 Helm values。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@ToString(onlyExplicitlyIncluded = true)
public class IstioHttpsInstallRequest {
    private String hostname;
    private String secretName;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String tlsCert;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String tlsKey;
}
