package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 卷键值映射项。 */
@Data
@Schema(description = "卷键值映射项")
public class KeyToPathDTO {

    @Schema(description = "键名")
    private String key;

    @Schema(description = "挂载路径")
    private String path;

    @Schema(description = "文件权限，可选十进制整数 0–511，420 对应八进制 0644", minimum = "0", maximum = "511")
    private Integer mode;

}
