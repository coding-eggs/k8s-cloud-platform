package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** projected 卷配置（把多个来源投影到同一目录）。 */
@Data
@Schema(description = "projected 卷配置（把多个来源投影到同一目录）")
public class ProjectedVolumeDTO {

    @Schema(description = "默认文件权限，可选十进制整数 0–511，420 对应八进制 0644", minimum = "0", maximum = "511")
    private Integer defaultMode;

    @Schema(description = "至少一个投影来源，每项只选一种类型，同卷内显式指定的文件路径不能重复")
    private List<ProjectedSourceDTO> sources;
}
