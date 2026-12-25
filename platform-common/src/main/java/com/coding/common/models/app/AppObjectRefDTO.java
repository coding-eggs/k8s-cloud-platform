package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 渲染出的一个对象身份（kind/namespace/name 足够做去重、prune 差集与状态查询）。 */
@Schema(description = "应用渲染生成的资源对象引用")
@Data
public class AppObjectRefDTO {

    @Schema(description = "API 版本")
    private String apiVersion;

    @Schema(description = "资源类型")
    private String kind;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "资源名称")
    private String name;

    @Schema(description = "资源 UID")
    private String objectUid;
    @Schema(description = "本次保留的应用节点标识")
    private String retainedNode;
}
