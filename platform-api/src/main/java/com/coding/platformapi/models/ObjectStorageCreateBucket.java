package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 建桶（仅管理员）：给指定租户建一个桶。
 *
 * <p>桶名由平台加租户前缀（{@code t-<租户短码>-<name>}），跨租户不会撞名。
 */
@Schema(description = "为指定租户创建存储桶的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageCreateBucket {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    /** 用户可读的名字部分（小写字母/数字/连字符） */
    @Schema(description = "用户可读的名字部分（小写字母/数字/连字符）")
    private String name;
    @Schema(description = "显示名称")
    private String displayName;
    /**
     * 桶容量上限（字节）；null = 不限。
     *
     * <p>真正的执行在 SeaweedFS（每桶 quota，超限写入 403）；这里存声明值，便于页面展示与重建。
     */
    @Schema(description = "桶容量上限（字节）；null = 不限")
    private Long quotaBytes;
}
