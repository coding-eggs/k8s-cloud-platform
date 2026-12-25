package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 对象元数据（HeadObject 的窄投影）。 */
@Schema(description = "存储对象的大小、内容类型与修改时间等元数据")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectStatDTO {
    @Schema(description = "对象键")
    private String key;
    @Schema(description = "对象大小（字节）")
    private long size;
    @Schema(description = "对象的 ETag")
    private String etag;
    @Schema(description = "内容类型")
    private String contentType;
    @Schema(description = "最后修改时间")
    private String lastModified;
}
