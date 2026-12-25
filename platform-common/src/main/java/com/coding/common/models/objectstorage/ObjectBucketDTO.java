package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 一个 S3 桶（SeaweedFS 的 ListBuckets 结果，仅用于对账/展示）。 */
@Schema(description = "S3 存储桶基本信息")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectBucketDTO {
    @Schema(description = "存储桶名称")
    private String name;
    /** ISO-8601；部分实现可能为空 */
    @Schema(description = "ISO-8601；部分实现可能为空")
    private String creationDate;
}
