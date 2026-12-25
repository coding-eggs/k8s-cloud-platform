package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 单个对象的元数据查询（HeadObject）。 */
@Schema(description = "单个存储对象的元数据查询条件")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStatRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "服务地址")
    private String endpoint;
    @Schema(description = "存储桶名称")
    private String bucket;
    @Schema(description = "待查询的对象键")
    private String key;
}
