package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.util.Date;
import lombok.Data;

/**
 * platform_user
 */
@Schema(description = "平台用户账号信息")
@Data
public class PlatformUser implements Serializable {

    @Schema(description = "用户标识")
    private String id;

    @Schema(description = "用户名")
    private String username;

    @Schema(description = "密码")
    private String password;

    @Schema(description = "显示名称")
    private String displayName;

    @Schema(description = "电子邮箱")
    private String email;

    /**
     * 1正常 0禁用
     */
    @Schema(description = "1正常 0禁用")
    private Byte status;

    /**
     * 用户类型
     */
    @Schema(description = "用户类型")
    private String type;

    /**
     * 来源：LOCAL/LDAP/OIDC
     */
    @Schema(description = "来源：LOCAL/LDAP/OIDC")
    private String source;

    @Schema(description = "最近登录时间")
    private Date lastLoginAt;

    @Schema(description = "创建时间")
    private Date createdAt;

    @Schema(description = "更新时间")
    private Date updatedAt;

    /**
     * 软删除时间，NULL = 未删除
     */
    @Schema(description = "软删除时间，NULL = 未删除")
    private Date deletedAt;

}