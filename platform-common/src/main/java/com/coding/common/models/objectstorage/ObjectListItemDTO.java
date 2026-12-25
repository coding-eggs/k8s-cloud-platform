package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 对象列表里的一行。 */
@Schema(description = "对象存储列表中的文件信息")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectListItemDTO {
    @Schema(description = "对象键")
    private String key;
    @Schema(description = "对象大小（字节）")
    private long size;
    /** ISO-8601 */
    @Schema(description = "最后修改时间（ISO-8601）")
    private String lastModified;
    @Schema(description = "对象的 ETag")
    private String etag;
}
