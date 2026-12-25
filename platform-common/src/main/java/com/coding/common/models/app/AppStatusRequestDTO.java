package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** platform-api → k8s-server：现读这些对象的就绪状态。 */
@Schema(description = "应用关联资源的状态查询请求")
@Data
public class AppStatusRequestDTO {

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "待查询的资源对象")
    private List<AppObjectRefDTO> objects;
}
