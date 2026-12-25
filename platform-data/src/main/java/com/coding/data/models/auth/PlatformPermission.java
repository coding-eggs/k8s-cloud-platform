package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * platform_permission
 */
@Schema(description = "平台权限及其资源与操作定义")
@Data
public class PlatformPermission implements Serializable {

    @Schema(description = "权限标识")
    private String id;

    /**
     * 权限域：K8S / Page / API 
     */
    @Schema(description = "权限域：K8S / Page / API")
    private String domain;

    /**
     * 所属服务（platform-api / platform-auth …），与网关路由的 service 对应；同一路径在不同服务里是不同端点
     */
    @Schema(description = "所属服务（platform-api / platform-auth …），与网关路由的 service 对应；同一路径在不同服务里是不同端点")
    private String service;

    /**
     * 资源：Deployment... / Page / API
     */
    @Schema(description = "资源：Deployment... / Page / API")
    private String resource;

    /**
     * 动作：create/update/delete/view/execute
     */
    @Schema(description = "动作：create/update/delete/view/execute")
    private String action;

    /**
     * 唯一标识
     */
    @Schema(description = "唯一标识")
    private String code;

    @Schema(description = "描述信息")
    private String description;

    @Schema(description = "创建时间")
    private Date createdAt;

    /**
     * 软删除时间，NULL = 未删除
     */
    @Schema(description = "软删除时间，NULL = 未删除")
    private Date deletedAt;

    private static final long serialVersionUID = 1L;
}