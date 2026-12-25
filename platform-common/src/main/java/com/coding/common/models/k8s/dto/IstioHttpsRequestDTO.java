package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.app.AppGatewayHttps;
import lombok.Data;
import lombok.ToString;

/** Istio 组件校验/导入网关证书的一次性请求。PEM 不能进入日志、Helm values 或组件快照。 */
@Schema(description = "Istio 网关 HTTPS 证书校验或导入请求")
@Data
@ToString(onlyExplicitlyIncluded = true)
public class IstioHttpsRequestDTO {
    @Schema(description = "集群标识")
    @ToString.Include
    private String clusterId;
    @Schema(description = "HTTPS 配置")
    @ToString.Include
    private AppGatewayHttps.Settings settings;
    @Schema(description = "TLS 证书")
    private String tlsCert;
    @Schema(description = "TLS 私钥")
    private String tlsKey;
}
