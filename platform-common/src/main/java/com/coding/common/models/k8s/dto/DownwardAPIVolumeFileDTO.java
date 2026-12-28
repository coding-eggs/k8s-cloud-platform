package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** downwardAPI 卷文件（fieldRef / resourceFieldRef 二选一）。 */
@Data
@Schema(description = "downwardAPI 卷文件（fieldRef / resourceFieldRef 二选一）")
public class DownwardAPIVolumeFileDTO {

    @Schema(description = "目录内的文件名")
    private String path;

    @Schema(description = "文件权限，可选十进制整数 0–511，420 对应八进制 0644", minimum = "0", maximum = "511")
    private Integer mode;

    @Schema(description = "Pod 字段引用")
    private ObjectFieldSelectorDTO fieldRef;

    @Schema(description = "容器资源引用")
    private ResourceFieldSelectorDTO resourceFieldRef;
}
