package com.coding.data.models.system;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 表示令牌关联的用户身份信息。 */
@Schema(description = "访问令牌关联的用户身份与权限信息")
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Data
public class TokenUserInfo {

    @Schema(description = "用户名")
    private String username;

    @Schema(description = "显示名称")
    private String displayName;

    @Schema(description = "电子邮箱")
    private String email;
    /**
     * 1正常 0禁用
     */
    @Schema(description = "1正常 0禁用")
    private Byte status;

    @Schema(description = "租户信息")
    private UserTenantInfo tenantInfo;

    /**
     * 平台域角色 code 列表（如 admin），与租户域 tenantInfo 并列、互不推导
     */
    @Schema(description = "平台域角色 code 列表（如 admin），与租户域 tenantInfo 并列、互不推导")
    private List<String> platformRoles;
    /** Navigation only. Populated by /user/me, never used for authorization. */
    @Schema(description = "是否显示切换到平台的导航入口，不用于授权")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean canSwitchToPlatform;

    /** 由 /user/me 填充，不写入授权列表。 */
    @Schema(description = "是否显示受限卷、Service 外部访问和控制面调度选项，提交时由服务端复核")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean canManageRestrictedResources;

    /** 兼容仍使用旧字段的应用表单，取值与受限配置展示资格一致。 */
    @Schema(description = "是否在应用表单中允许选择宿主机目录，仅用于界面展示，提交时由服务端复核")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean canUseAppHostPath;

    /** 当前上下文权限点 code 闭包（平台族角色 + 若有租户上下文再并租户族角色）。
     *  ⚠️ 2026-10-09 起**不再写进 token**（太长且有保鲜期）—— token 里该字段为空，
     *  由 /user/me 现算填充（唯一算法见 com.coding.common.components.jwt.PermissionClosureService）。
     *  仅当回滚开关 platform.jwt.permissions-in-token=true 时才照旧签发。 */
    @Schema(description = "当前上下文的有效权限编码集合")
    private List<String> permissions;

}
