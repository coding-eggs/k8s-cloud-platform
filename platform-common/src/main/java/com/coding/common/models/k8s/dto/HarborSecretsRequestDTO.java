package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Harbor 管理口令与 secretKey 的 Secret（S3.6 组件安装用）。
 *
 * <p>口令由 k8s-server 在集群内生成、只写进 Secret；platform-api 只在真正调 Harbor API
 * 时读取它。已存在（两个键都在）时原样保留，升级不轮换。
 */
@Schema(description = "Harbor 管理密码和密钥的 Secret 配置请求")
@Data
@NoArgsConstructor
public class HarborSecretsRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    /** Secret 所在命名空间（= Harbor 的 release 命名空间） */
    @Schema(description = "Secret 所在命名空间（= Harbor 的 release 命名空间）")
    private String namespace;
    /** Secret 名（平台固定 platform-harbor-secrets） */
    @Schema(description = "Secret 名（平台固定 platform-harbor-secrets）")
    private String secretName;
}
