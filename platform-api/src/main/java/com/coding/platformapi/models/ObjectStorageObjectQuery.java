package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 列对象：桶 + 前缀 + 游标分页。 */
@Schema(description = "按存储桶和对象键前缀分页查询对象的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStorageObjectQuery {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "存储桶标识")
    private String bucketId;
    @Schema(description = "对象键前缀")
    private String prefix;
    /** 上一页最后一个 key */
    @Schema(description = "上一页最后一个 key")
    private String after;
    @Schema(description = "本次查询最多返回的键数")
    private Integer maxKeys;
    /** 分组分隔符（"/" = 按目录下钻；空 = 扁平递归） */
    @Schema(description = "分组分隔符（\"/\" = 按目录下钻；空 = 扁平递归）")
    private String delimiter;
}
