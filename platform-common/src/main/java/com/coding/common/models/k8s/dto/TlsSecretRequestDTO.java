package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 把一对 PEM 证书/私钥写成 {@code kubernetes.io/tls} Secret（platform-api → k8s-server）。
 *
 * <p>证书只在这一次请求里出现：不落 values、不进操作快照、不回显（与外部库口令同一条规矩）。
 * 用于 Harbor 的 HTTPS（{@code harbor/harbor-tls} 或 {@code istio-system/harbor-tls}）。
 */
@Schema(description = "将证书与私钥写入 TLS Secret 的请求")
@Data
public class TlsSecretRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "Secret 名称")
    private String secretName;
    /** 证书链（PEM，含中间证书，顺序：域名证书在前） */
    @Schema(description = "证书链（PEM，含中间证书，顺序：域名证书在前）")
    private String certPem;
    /** 私钥（PEM，不能带口令） */
    @Schema(description = "私钥（PEM，不能带口令）")
    private String keyPem;
}
