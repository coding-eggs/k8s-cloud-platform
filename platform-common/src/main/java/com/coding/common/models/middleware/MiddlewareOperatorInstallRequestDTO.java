package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** platform-api → k8s-server：安装/升级某款中间件的 Operator。 */
@Schema(description = "在目标集群安装中间件 Operator 的请求")
@Data
public class MiddlewareOperatorInstallRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "中间件产品编码")
    private String code;

    /** 镜像仓库：非空时 Operator chart 的默认镜像（含 RabbitMQ 等 workload 镜像）一并改写 */
    @Schema(description = "镜像仓库：非空时 Operator chart 的默认镜像（含 RabbitMQ 等 workload 镜像）一并改写")
    private String imageRegistryHost;
    @Schema(description = "镜像仓库项目")
    private String imageRegistryProject;
}
