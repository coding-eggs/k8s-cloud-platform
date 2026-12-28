package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** Pod 证书投影。证书包、私钥和证书链至少指定一个输出文件，各路径不能重复。 */
@Data
@Schema(description = "Kubelet 申请并轮换 Pod 证书。证书包、私钥和证书链至少填写一个相对路径，各路径不能重复")
public class PodCertificateProjectionDTO {

    @Schema(description = "Pod 证书请求使用的签名者名（必填）")
    private String signerName;

    @Schema(description = "Kubelet 生成的密钥类型：RSA3072/RSA4096/ECDSAP256/ECDSAP384/ECDSAP521/ED25519（必填）")
    private String keyType;

    @Schema(description = "凭据 bundle 写入路径（单文件：PKCS#8 私钥 + 证书链，推荐）")
    private String credentialBundlePath;

    @Schema(description = "单独写入私钥的相对路径")
    private String keyPath;

    @Schema(description = "单独写入证书链的相对路径")
    private String certificateChainPath;

    @Schema(description = "证书最大有效期秒数（缺省 86400；下限 3600，上限 7862400）")
    private Integer maxExpirationSeconds;

    @Schema(description = "透传给 signer 的附加注解（key 须带域名前缀）")
    private Map<String, String> userAnnotations;

}
