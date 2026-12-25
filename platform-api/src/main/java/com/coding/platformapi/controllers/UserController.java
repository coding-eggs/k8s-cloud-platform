package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.auth.PlatformRole;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.models.UserCreateRequest;
import com.coding.platformapi.models.UserKeyRequest;
import com.coding.platformapi.models.UserRoleGrantRequest;
import com.coding.platformapi.models.UserUpdateRequest;
import com.coding.platformapi.services.CurrentUserQuery;
import com.coding.platformapi.services.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户管理（接口级鉴权在平台网关（表驱动），platform:user:manage）。
 * /me 与 /my-tenants 为登录即接口（ExemptPaths 豁免权限点，仅需 authenticated），供 SPA 引导权限与租户切换器。
 */
@Tag(name = "用户管理", description = "平台用户创建/修改/删除/查询 + 平台域角色授予/回收 + 当前用户上下文")
@RestController
@RequestMapping("/user")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final CurrentUserQuery currentUserQuery;

    /**
     * 当前用户信息。
     *
     * @return 统一响应，数据类型为 TokenUserInfo
     */
    @PostMapping("/me")
    @Operation(summary = "当前用户信息", description = "登录即可，无需权限点；返回 token 上下文（含 permissions/platformRoles/tenantInfo），供前端引导")
    public ResponseData<TokenUserInfo> me() {
        return new ResponseData<>(currentUserQuery.me());
    }

    /**
     * 我所属的租户。
     *
     * @return 封装在统一响应中的 PlatformTenant 列表
     */
    @PostMapping("/my-tenants")
    @Operation(summary = "我所属的租户", description = "登录即可，无需权限点；返回未删除租户简表，供租户切换器")
    public ResponseData<List<PlatformTenant>> myTenants() {
        return new ResponseData<>(currentUserQuery.myTenants());
    }

    /**
     * 创建用户。
     *
     * @param request 创建用户请求
     * @return 统一响应，数据类型为 PlatformUser
     */
    @PostMapping("/create")
    @Operation(summary = "创建用户", description = "用户名唯一，密码 BCrypt 加密存储；type=TENANT_USER、source=LOCAL")
    @Auditable(action = AuditAction.USER_CREATE, target = "#request.username")
    public ResponseData<PlatformUser> create(@RequestBody UserCreateRequest request) {
        return new ResponseData<>(userService.create(request));
    }

    /**
     * 修改用户。
     *
     * @param request 修改用户请求（用户名不可改：它是登录名，会话与审计都按它记）
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/update")
    @Operation(summary = "修改用户", description = "改显示名 / 邮箱 / 状态（用户名不可改）。不能禁用自己或最后一个可用的平台管理员；"
            + "禁用对已登录会话最多 30 秒后生效")
    @Auditable(action = AuditAction.USER_UPDATE, target = "#request.id")
    public ResponseData<Void> update(@RequestBody UserUpdateRequest request) {
        userService.update(request);
        return new ResponseData<>();
    }

    /**
     * 删除用户。
     *
     * @param request 用户 id 请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/delete")
    @Operation(summary = "删除用户", description = "软删除，同时收回全部平台角色、租户成员关系与租户内角色；"
            + "用户名不释放。不能删除自己或最后一个可用的平台管理员")
    @Auditable(action = AuditAction.USER_DELETE, target = "#request.id")
    public ResponseData<Void> delete(@RequestBody UserKeyRequest request) {
        userService.delete(request.getId());
        return new ResponseData<>();
    }

    /**
     * 用户列表。
     *
     * @return 封装在统一响应中的 PlatformUser 列表
     */
    @PostMapping("/list")
    @Operation(summary = "用户列表", description = "全部未删除用户")
    public ResponseData<List<PlatformUser>> list() {
        return new ResponseData<>(userService.list());
    }

    /**
     * 用户详情。
     *
     * @param request 用户 id 请求
     * @return 统一响应，数据类型为 PlatformUser
     */
    @PostMapping("/get")
    @Operation(summary = "用户详情")
    public ResponseData<PlatformUser> get(@RequestBody UserKeyRequest request) {
        return new ResponseData<>(userService.get(request.getId()));
    }

    /**
     * 授予平台角色。
     *
     * @param request 用户↔平台角色授予/回收请求
     * @return 封装在统一响应中的 String 列表
     */
    @PostMapping("/platformRole/grant")
    @Operation(summary = "授予平台角色",
            description = "uk_user_role 唯一索引兜幂等，重复授予不报错。返回提示语（该用户若仍是某些租户的成员，"
                    + "说清那些关系现在只影响切换器的可见范围）")
    @Auditable(action = AuditAction.USER_PLATFORM_ROLE_GRANT, target = "#request.userId + ' / ' + #request.roleId")
    public ResponseData<List<String>> grant(@RequestBody UserRoleGrantRequest request) {
        return new ResponseData<>(userService.grantPlatformRole(request.getUserId(), request.getRoleId()));
    }

    /**
     * 回收平台角色。
     *
     * @param request 用户↔平台角色授予/回收请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/platformRole/revoke")
    @Operation(summary = "回收平台角色")
    @Auditable(action = AuditAction.USER_PLATFORM_ROLE_REVOKE, target = "#request.userId + ' / ' + #request.roleId")
    public ResponseData<Void> revoke(@RequestBody UserRoleGrantRequest request) {
        userService.revokePlatformRole(request.getUserId(), request.getRoleId());
        return new ResponseData<>();
    }

    /**
     * 用户已持平台角色。
     *
     * @param request 用户 id 请求
     * @return 封装在统一响应中的 PlatformRole 列表
     */
    @PostMapping("/platformRole/list")
    @Operation(summary = "用户已持平台角色", description = "回显：仅启用 + 未删除 + PLATFORM 族；供用户管理对话框展示当前持有与授予/回收操作")
    public ResponseData<List<PlatformRole>> platformRoleList(@RequestBody UserKeyRequest request) {
        return new ResponseData<>(userService.platformRolesOf(request.getId()));
    }
}
