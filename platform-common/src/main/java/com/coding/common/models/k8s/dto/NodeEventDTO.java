package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 节点相关事件：节点自身（involvedObject=Node）+ 该节点 kubelet 上报的事件（reportingInstance/source.host 匹配节点身份）。 */
@Schema(description = "与节点关联的 Kubernetes 事件")
@Data
public class NodeEventDTO {
    @Schema(description = "原因说明")
    private String reason;
    @Schema(description = "事件内容")
    private String message;
    /** Normal / Warning */
    @Schema(description = "类型（Normal / Warning）")
    private String type;
    @Schema(description = "事件发生次数")
    private Integer count;
    @Schema(description = "首次发生时间")
    private String firstTimestamp;
    @Schema(description = "最近一次发生时间")
    private String lastTimestamp;
    /** 涉及对象类型（involvedObject.kind）：Node / Pod / … */
    @Schema(description = "涉及对象类型（involvedObject.kind）：Node / Pod / …")
    private String kind;
    /** 涉及对象名（involvedObject.name） */
    @Schema(description = "涉及对象名（involvedObject.name）")
    private String objectName;
    /** 涉及对象命名空间（Pod 等 namespaced 对象才有） */
    @Schema(description = "涉及对象命名空间（Pod 等 namespaced 对象才有）")
    private String namespace;
}
