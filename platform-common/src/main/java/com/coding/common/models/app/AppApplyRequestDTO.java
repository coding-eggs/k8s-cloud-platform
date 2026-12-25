package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Set;

/** platform-api → k8s-server：把合并后的清单 SSA 到集群。 */
@Schema(description = "向集群应用合并后资源清单的请求")
@Data
public class AppApplyRequestDTO {

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "本次保留的节点集合")
    private Set<String> retainedNodes;
    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "资源清单")
    private String manifest;

    /** 非空：只下发这些 kind（ROUTE 阶段只下发路由） */
    @Schema(description = "非空：只下发这些 kind（ROUTE 阶段只下发路由）")
    private Set<String> onlyKinds;

    /** 非空：跳过这些 kind（APPLY 阶段先不下发路由，等工作负载就绪） */
    @Schema(description = "非空：跳过这些 kind（APPLY 阶段先不下发路由，等工作负载就绪）")
    private Set<String> skipKinds;
}
