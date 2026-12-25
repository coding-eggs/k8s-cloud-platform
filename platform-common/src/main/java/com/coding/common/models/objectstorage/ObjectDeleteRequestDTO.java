package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 删除单个对象。
 *
 * <p>v1 只删**一个 key**：S3 没有目录，按前缀批量删一次可能删掉一整片（误点代价太大）。
 * 要清空目录得单独设计（列举 + 二次确认 + 条数上限）。
 */
@Schema(description = "删除存储桶内单个对象的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectDeleteRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "服务地址")
    private String endpoint;
    @Schema(description = "存储桶名称")
    private String bucket;
    @Schema(description = "待删除的对象键")
    private String key;
}
