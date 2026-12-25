package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Date;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 桶列表项（台账 + 有效凭据数）。 */
@Schema(description = "存储桶基本信息与有效凭据数量")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageBucketView {
    @Schema(description = "存储桶标识")
    private String id;
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "存储桶名称")
    private String bucket;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "显示名称")
    private String displayName;
    @Schema(description = "存储桶状态")
    private String status;
    @Schema(description = "创建人")
    private String createdBy;
    @Schema(description = "创建时间")
    private Date createdAt;
    /** 当前有效凭据数 */
    @Schema(description = "当前有效凭据数")
    private int credentialCount;
    /** 桶容量上限（字节）；null = 不限 */
    @Schema(description = "桶容量上限（字节）；null = 不限")
    private Long quotaBytes;
    /** 是否允许匿名读（知道完整路径即可下载，不能列目录） */
    @Schema(description = "是否允许匿名读（知道完整路径即可下载，不能列目录）")
    private boolean anonymousRead;
}
