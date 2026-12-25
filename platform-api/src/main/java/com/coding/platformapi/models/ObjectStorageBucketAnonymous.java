package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 开/关桶的匿名读（仅管理员）。
 *
 * <p>只给 {@code Read}、不给列目录：知道完整对象路径就能下载，但列不出桶里的文件。
 * 保存后 S3 网关会滚动一次（配置只在启动时读），秒级。
 */
@Schema(description = "存储桶匿名读取权限设置")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageBucketAnonymous {
    @Schema(description = "存储桶标识")
    private String bucketId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "是否允许匿名读取")
    private Boolean anonymousRead;
}
