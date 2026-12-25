package com.coding.data.models.system;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.util.Date;

/** 一个中间件实例（表 platform_middleware_instance）：Operator 的 CR 或 Nacos 的 release。 */
@Schema(description = "中间件实例基本信息与部署状态")
@Data
public class PlatformMiddlewareInstance {

    @Schema(description = "中间件实例标识")
    private String id;
    @JsonIgnore
    private String allocationId;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 中间件 code */
    @Schema(description = "中间件 code")
    private String code;

    /** SINGLE / CLUSTER / SENTINEL / STANDALONE / HA */
    @Schema(description = "模式（SINGLE / CLUSTER / SENTINEL / STANDALONE / HA）")
    private String mode;

    /** K8s 对象名，平台生成：mw-<code>-<8hex> */
    @Schema(description = "K8s 对象名，平台生成：mw--<8hex>")
    private String name;

    @Schema(description = "显示名称")
    private String displayName;

    @Schema(description = "实例版本")
    private String version;

    /** 表单规格 JSON（不含凭据） */
    @Schema(description = "表单规格 JSON（不含凭据）")
    private String specJson;

    /** CREATING / READY / DEGRADED / FAILED / DELETING */
    @Schema(description = "状态（CREATING / READY / DEGRADED / FAILED / DELETING）")
    private String status;

    @Schema(description = "状态说明")
    private String message;

    @Schema(description = "租户标识")
    private String tenantId;

    /** 创建它的应用（画布建的实例才有）；空 = 中间件商店直接建的 */
    @Schema(description = "创建它的应用（画布建的实例才有）；空 = 中间件商店直接建的")
    private String appId;

    /** 应用里的节点 key */
    @Schema(description = "应用里的节点 key")
    private String appNodeId;

    /** 来源应用名（非列：查询时按 appId 补，实例页展示用） */
    @Schema(description = "来源应用名（非列：查询时按 appId 补，实例页展示用）")
    private String appName;

    /** 集群名（非列：列表跨集群展示用，查询时补；集群已删除时为 null） */
    @Schema(description = "集群名（非列：列表跨集群展示用，查询时补；集群已删除时为 null）")
    private String clusterName;

    @Schema(description = "创建人")
    private String createdBy;

    @Schema(description = "创建时间")
    private Date createdAt;

    @Schema(description = "更新时间")
    private Date updatedAt;

    @Schema(description = "删除时间")
    private Date deletedAt;
}
