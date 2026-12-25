package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * platform-api → k8s-server：删除差集对象。
 *
 * <p>{@code deletePvc=false}（默认）时跳过 PVC —— 它承载数据，误删不可恢复；
 * 只有节点被移除且用户显式确认时才置 true。
 */
@Schema(description = "应用资源清理请求")
@Data
public class AppPruneRequestDTO {

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "待清理的资源对象")
    private List<AppObjectRefDTO> objects;

    @Schema(description = "是否删除持久卷声明")
    private boolean deletePvc;
}
