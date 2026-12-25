package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * platform_tenant
 */
@Schema(description = "租户基本信息与启用状态")
@Data
public class PlatformTenant implements Serializable {
    @Schema(description = "租户标识")
    private String id;

    @Schema(description = "租户名称")
    private String name;

    /**
     * 租户标识
     */
    @Schema(description = "租户标识")
    private String serviceAccount;

    @Schema(description = "租户状态")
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