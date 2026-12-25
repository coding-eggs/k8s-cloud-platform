package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** 图上的一个节点。{@code key} 在应用内唯一，决定 K8s 对象名（{@code <slug>-<key>}）。 */
@Schema(description = "应用拓扑中的节点与配置参数")
@Data
public class AppNodeDTO {

    @Schema(description = "应用内唯一的节点键")
    private String key;

    /** SERVICE / WORKER（平台不支持 CronJob）。 */
    @Schema(description = "SERVICE / WORKER（平台不支持 CronJob）")
    private String kind;

    @Schema(description = "节点配置参数")
    private Map<String, Object> params;
}
