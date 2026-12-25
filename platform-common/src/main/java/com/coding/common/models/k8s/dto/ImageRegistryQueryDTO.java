package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 「列出内置 chart 用到的镜像」的查询参数（镜像仓库可空 = 不改写）。 */
@Schema(description = "内置 Helm Chart 镜像清单查询条件")
@Data
public class ImageRegistryQueryDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "镜像仓库主机地址")
    private String imageRegistryHost;
    @Schema(description = "镜像仓库项目")
    private String imageRegistryProject;
}
