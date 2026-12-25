package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.data.models.auth.PlatformRole;
import com.coding.platformapi.models.RoleCreateRequest;
import com.coding.platformapi.models.RoleKeyRequest;
import com.coding.platformapi.models.RolePermissionSaveRequest;
import com.coding.platformapi.models.RoleUpdateRequest;
import com.coding.platformapi.services.RoleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 角色管理（接口级鉴权在平台网关（表驱动）：写操作 platform:role:manage，
 * 读操作 platform:role:read；端点行见 V2026_09_24_2__rbac_seed.sql，
 * /permission/assignable 的行见 V2026_10_08_3__role_assignable_permissions.sql）
 */
@Tag(name = "角色管理", description = "角色列表/创建/修改/删除 + 权限勾选保存与回显")
@RestController
@RequestMapping("/role")
@RequiredArgsConstructor
public class RoleController {

    private final RoleService roleService;

    /**
     * 角色列表。
     *
     * @return 封装在统一响应中的 PlatformRole 列表
     */
    @Operation(summary = "角色列表")
    @PostMapping("/list")
    public ResponseData<List<PlatformRole>> list() {
        return new ResponseData<>(roleService.list());
    }

    /**
     * 创建角色。
     *
     * @param r 创建角色请求
     * @return 统一响应，数据类型为 PlatformRole
     */
    @Operation(summary = "创建角色")
    @PostMapping("/create")
    @Auditable(action = AuditAction.ROLE_CREATE, target = "#r.code")
    public ResponseData<PlatformRole> create(@RequestBody RoleCreateRequest r) {
        return new ResponseData<>(roleService.create(r));
    }

    /**
     * 修改角色（只改名称与描述；编码、角色族不可改；内置角色可改名）。
     *
     * @param r 修改角色请求：只改名称与描述（编码、角色族不可改，内置角色同样可改名）
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "修改角色（只改名称与描述；编码、角色族不可改；内置角色可改名）")
    @PostMapping("/update")
    @Auditable(action = AuditAction.ROLE_UPDATE, target = "#r.id")
    public ResponseData<Void> update(@RequestBody RoleUpdateRequest r) {
        roleService.update(r);
        return new ResponseData<>();
    }

    /**
     * 删除角色（内置角色拒绝）。
     *
     * @param r 角色 id 请求
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "删除角色（内置角色拒绝）")
    @PostMapping("/delete")
    @Auditable(action = AuditAction.ROLE_DELETE, target = "#r.id")
    public ResponseData<Void> delete(@RequestBody RoleKeyRequest r) {
        roleService.delete(r.getId());
        return new ResponseData<>();
    }

    /**
     * 保存角色权限（全量重存，scope 不变量校验）。
     *
     * @param r 角色权限勾选保存请求（全量重存）
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "保存角色权限（全量重存，scope 不变量校验）")
    @PostMapping("/permission/save")
    @Auditable(action = AuditAction.ROLE_PERMISSION_SAVE, target = "#r.roleId")
    public ResponseData<Void> save(@RequestBody RolePermissionSaveRequest r) {
        roleService.savePermissions(r.getRoleId(), r.getPermissionCodes());
        return new ResponseData<>();
    }

    /**
     * 查看角色已勾选权限 code（配置页回显）。
     *
     * @param r 角色 id 请求
     * @return 封装在统一响应中的 String 列表
     */
    @Operation(summary = "查看角色已勾选权限 code（配置页回显）")
    @PostMapping("/permission/list")
    public ResponseData<List<String>> permsOf(@RequestBody RoleKeyRequest r) {
        return new ResponseData<>(roleService.permissionCodesOf(r.getId()));
    }

    /**
     * 查看该角色可分配的权限点（勾选列表数据源；可分配范围由后端判定）。
     *
     * @param r 角色 id 请求
     * @return 封装在统一响应中的 PlatformPermission 列表
     */
    @Operation(summary = "查看该角色可分配的权限点（勾选列表数据源；可分配范围由后端判定）")
    @PostMapping("/permission/assignable")
    public ResponseData<List<PlatformPermission>> assignable(@RequestBody RoleKeyRequest r) {
        return new ResponseData<>(roleService.assignablePermissions(r.getId()));
    }
}
