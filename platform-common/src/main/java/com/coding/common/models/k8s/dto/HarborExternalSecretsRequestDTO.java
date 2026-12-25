package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Harbor 使用外部 PostgreSQL / Redis 时的口令 Secret（S3.6）。
 *
 * <p>口令由 platform-api 随安装请求传入、由 k8s-server 写进 Secret，**不进 values 快照**。
 * 编辑时口令留空 = 沿用已有 Secret（k8s-server 会拒绝「留空且 Secret 不存在」）。
 */
@Schema(description = "Harbor 外部数据库与 Redis 的凭据配置请求")
@Data
@NoArgsConstructor
public class HarborExternalSecretsRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    /** Secret 所在命名空间（= Harbor 的 release 命名空间） */
    @Schema(description = "Secret 所在命名空间（= Harbor 的 release 命名空间）")
    private String namespace;

    @Schema(description = "是否使用外部数据库")
    private boolean databaseExternal;
    /** 键名：password */
    @Schema(description = "键名：password")
    private String databaseSecretName;
    @Schema(description = "数据库密码")
    private String databasePassword;

    @Schema(description = "是否使用外部 Redis")
    private boolean redisExternal;
    /** 键名：REDIS_PASSWORD（可选 REDIS_USERNAME） */
    @Schema(description = "键名：REDIS_PASSWORD（可选 REDIS_USERNAME）")
    private String redisSecretName;
    @Schema(description = "Redis 用户名")
    private String redisUsername;
    @Schema(description = "Redis 密码")
    private String redisPassword;
}
