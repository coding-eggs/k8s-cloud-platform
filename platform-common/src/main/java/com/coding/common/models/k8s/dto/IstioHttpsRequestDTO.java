package com.coding.common.models.k8s.dto;

import com.coding.common.models.app.AppGatewayHttps;
import lombok.Data;
import lombok.ToString;

/** Istio 组件校验/导入网关证书的一次性请求。PEM 不能进入日志、Helm values 或组件快照。 */
@Data
@ToString(onlyExplicitlyIncluded = true)
public class IstioHttpsRequestDTO {
    @ToString.Include
    private String clusterId;
    @ToString.Include
    private AppGatewayHttps.Settings settings;
    private String tlsCert;
    private String tlsKey;
}
