package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Date;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 某租户的桶配额与当前用量。 */
@Schema(description = "租户的存储桶数量配额与当前用量")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageQuotaView {
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "已使用的存储桶数量")
    private int used;
    @Schema(description = "存储桶数量上限")
    private int maxBuckets;
    @Schema(description = "更新人")
    private String updatedBy;
    @Schema(description = "更新时间")
    private Date updatedAt;
}
