package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** Pod 文件选择器。 */
@Data
@Schema(description = "Pod 文件选择器")
public class FileKeySelectorDTO {

    @Schema(description = "文件内的键")
    private String key;

    @Schema(description = "是否可选")
    private Boolean optional;

    @Schema(description = "文件路径")
    private String path;

    @Schema(description = "卷名称")
    private String volumeName;
}
