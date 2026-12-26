package com.coding.common.models.k8s;

import com.coding.common.models.k8s.dto.OwnerReferenceDTO;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

import java.util.Map;

/**
 * 资源 DTO 统一基类 = 统一请求载体：身份字段（clusterId/tenantId/name/namespace）+ list 查询条件。
 * 子类必须覆写 {@link #getApiPath()} 声明 k8s-server 上的固定端点路径
 * （api 侧通用 client 的路径约定唯一来源；无独立 HTTP 端点的资源返回 null）。
 */
@Schema(description = "Kubernetes 资源定位与列表查询的公共参数")
@Data
public abstract class BaseResources implements NamespacedResourceDTO {

    @Schema(description = "集群标识", name = "集群id")
    private String clusterId;

    @Schema(description = "租户标识", name = "租户id")
    private String tenantId;

    @Schema(description = "Kubernetes 资源类型", name = "kind")
    private String kind;

    @Schema(description = "资源名称", name = "名称")
    private String name;

    @Schema(description = "命名空间名称", name = "命名空间")
    private String namespace;

    @Schema(description = "资源注解")
    private Map<String, Object> annotations;

    @Schema(description = "标签键值对", name = "labels")
    private Map<String, String> labels;

    /**
     * 受管来源：{@code COMPONENT}（平台组件）/ {@code MIDDLEWARE}（中间件实例），null = 用户资源。
     * <p>由 k8s-server 计算并回填；前端据此把行内动作置灰，后端同时拒绝写入（不是只靠前端）。
     */
    @Schema(description = "受管来源，COMPONENT 表示平台组件，MIDDLEWARE 表示中间件实例，空值表示用户资源", name = "managedBy")
    private String managedBy;

    /** 属主引用 metadata.ownerReferences（仅查询返回；用于判定资源是否由受管对象派生） */
    @Schema(description = "属主引用")
    private List<OwnerReferenceDTO> ownerReferences;

    @Schema(description = "查询时的字段选择器", name = "通过字段筛选")
    private String fieldSelector;

    /** list 查询条件（仅 list 生效，其余操作忽略）：K8s 原生标签选择器语法，原样透传 */
    @Schema(description = "list 查询条件（仅 list 生效，其余操作忽略）：K8s 原生标签选择器语法，原样透传", name = "标签选择器（仅 list）")
    private String labelSelector;

    /**
     * 提供执行面资源请求的基础路径。
     *
     * @return k8s-server 上的固定路径，如 {@code /pods}，无独立 HTTP 端点时返回 {@code null}
     */
    @Schema(description = "资源在 k8s-server 中的端点路径，无独立端点时为空")
    public abstract String getApiPath();

}
