package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** platform-api → k8s-server：渲染一个应用的图。 */
@Schema(description = "将应用拓扑渲染为资源清单的请求")
@Data
public class AppRenderRequestDTO {

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "保留的节点集合")
    private Set<String> retainedNodes;
    @Schema(description = "上一版资源清单")
    private String previousManifest;
    @Schema(description = "是否为预览")
    private boolean preview;
    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "应用标识")
    private String appId;

    @Schema(description = "应用短名")
    private String appSlug;

    /** 目标版本号（只用于注解与快照标识，不参与渲染决策） */
    @Schema(description = "目标版本号（只用于注解与快照标识，不参与渲染决策）")
    private Integer revision;

    @Schema(description = "应用规格")
    private AppSpecDTO spec;

    /** 节点 key → 要注入的环境变量（由 platform-api 的依赖解析产出） */
    @Schema(description = "节点 key → 要注入的环境变量（由 platform-api 的依赖解析产出）")
    private Map<String, List<AppInjectDTO>> injectByNode;
}
