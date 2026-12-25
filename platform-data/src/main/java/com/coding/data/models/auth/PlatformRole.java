package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * platform_role
 */
@Schema(description = "平台角色基本信息")
@Data
public class PlatformRole implements Serializable {
    @Schema(description = "角色标识")
    private String id;

    @Schema(description = "角色名称")
    private String name;

    @Schema(description = "角色编码")
    private String code;

    @Schema(description = "描述信息")
    private String description;

    /** 角色族：PLATFORM / TENANT（RoleScope.name()） */
    @Schema(description = "角色族：PLATFORM / TENANT（RoleScope.name()）")
    private String scope;

    /** 内置角色：1 不可删、code/scope 不可改；0 可编辑 */
    @Schema(description = "内置角色：1 不可删、code/scope 不可改；0 可编辑")
    private Byte builtIn;

    @Schema(description = "角色状态")
    private Byte status;

    @Schema(description = "创建时间")
    private Date createdAt;

    @Schema(description = "更新时间")
    private Date updatedAt;

    /**
     * 软删除时间，NULL = 未删除
     */
    @Schema(description = "软删除时间，NULL = 未删除")
    private Date deletedAt;

    private static final long serialVersionUID = 1L;
}