package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * GatewayClass DTO（{@code gateway.networking.k8s.io/v1}，**集群级**、平台管理面）。
 * <p>spec 只有三个字段（controllerName 必填 / parametersRef / description），故<b>全建模、无需 fetch-overlay</b>。
 * status 只取 conditions（supportedFeatures 是实现细节，要看全量走 YAML tab）。
 * <p>端点走 k8s-server {@code /gatewayclasses}（{@code AbstractClusterResourceController} → PLATFORM 边界，admin client）。
 */
@Schema(description = "集群级网关类别 GatewayClass")
@Data
@EqualsAndHashCode(callSuper = true)
public class GatewayClassDTO extends BaseResources {

    /** spec.controllerName（必填）：实现本 GatewayClass 的控制器域名，如 istio.io/gateway-controller */
    @Schema(description = "spec.controllerName（必填）：实现本 GatewayClass 的控制器域名，如 istio.io/gateway-controller")
    private String controllerName;

    /** spec.parametersRef（可选）：指向控制器私有配置 CRD 的引用 */
    @Schema(description = "spec.parametersRef（可选）：指向控制器私有配置 CRD 的引用")
    private ParametersRef parametersRef;

    /** spec.description（可选）：人类可读说明 */
    @Schema(description = "spec.description（可选）：人类可读说明")
    private String description;

    /** status.conditions（只读）：Accepted 等 */
    @Schema(description = "status.conditions（只读）：Accepted 等")
    private List<ConditionDTO> conditions;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /**
     * spec.parametersRef：{@code group}/{@code kind}/{@code name} 必填。
     * <p>{@code namespace} 仅在目标为<b>命名空间级</b>资源时出现 —— 本对象自身集群级，
     * 但被引用的配置 CRD 可以是命名空间级的。
     */
    @Schema(description = "网关类别使用的参数资源引用")
    @Data
    public static class ParametersRef {
        @Schema(description = "引用资源所属 API 组")
        private String group;
        @Schema(description = "引用资源类型")
        private String kind;
        @Schema(description = "引用资源名称")
        private String name;
        @Schema(description = "命名空间名称")
        private String namespace;
    }

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/gatewayclasses";
    }

}
