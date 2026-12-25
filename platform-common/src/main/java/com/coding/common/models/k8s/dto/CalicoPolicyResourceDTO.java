package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** Calico 集群级主机端点和全局网络策略。保留完整 spec，身份和所有权由服务端判定。 */
@Schema(description = "Calico 主机端点与全局网络策略资源")
@Data
public class CalicoPolicyResourceDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "标签选择器")
    private String labelSelector;
    @Schema(description = "API 版本")
    private String apiVersion;
    @Schema(description = "策略资源类型")
    private String kind;
    @Schema(description = "策略资源名称")
    private String name;
    @Schema(description = "标签键值对")
    private Map<String, String> labels;
    @Schema(description = "资源注解")
    private Map<String, String> annotations;
    @Schema(description = "策略规格")
    private Map<String, Object> spec;
    @Schema(description = "资源版本号")
    private String resourceVersion;
    @Schema(description = "资源创建时间")
    private String creationTime;
    @Schema(description = "是否受管")
    private boolean managed;
    @Schema(description = "只读原因")
    private String readOnlyReason;
}
