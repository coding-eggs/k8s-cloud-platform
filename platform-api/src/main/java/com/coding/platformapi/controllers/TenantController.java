package com.coding.platformapi.controllers;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.models.AllocationCreateRequest;
import com.coding.platformapi.models.AllocationQueryRequest;
import com.coding.platformapi.models.MemberAddRequest;
import com.coding.platformapi.models.MemberRemoveRequest;
import com.coding.platformapi.models.MemberRoleRequest;
import com.coding.platformapi.models.TenantCreateRequest;
import com.coding.platformapi.models.TenantKeyRequest;
import com.coding.platformapi.models.TenantMemberView;
import com.coding.platformapi.models.TenantUpdateRequest;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.security.TenantContextResolver;
import com.coding.platformapi.services.NamespaceAllocationService;
import com.coding.platformapi.services.TenantMemberService;
import com.coding.platformapi.services.TenantService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 租户管理的管理面接口。 */
@Tag(name = "租户管理", description = "租户 CRUD + 命名空间分配（给租户分配命名空间）+ 租户成员/角色管理")
@RestController
@RequestMapping("/tenant")
public class TenantController {

    @Autowired
    private TenantService tenantService;

    @Autowired
    private NamespaceAllocationService allocationService;

    @Autowired
    private TenantMemberService memberSvc;

    @Autowired
    private TenantContextResolver ctx;

    @Autowired
    private AuthContext auth;

    /**
     * 创建租户。
     *
     * @param request 创建租户请求
     * @return 统一响应，数据类型为 PlatformTenant
     */
    @PostMapping("/create")
    @Operation(summary = "创建租户", description = "校验 serviceAccount 命名规范与唯一性，入库后在各启用集群创建 SA（tn-<serviceAccount>）")
    @Auditable(action = AuditAction.TENANT_CREATE, target = "#request.name")
    public ResponseData<PlatformTenant> create(@RequestBody TenantCreateRequest request) {
        return new ResponseData<>(tenantService.create(request));
    }

    /**
     * 租户列表。
     *
     * @return 封装在统一响应中的 PlatformTenant 列表
     */
    @PostMapping("/list")
    @Operation(summary = "租户列表")
    public ResponseData<List<PlatformTenant>> list() {
        return new ResponseData<>(tenantService.list());
    }

    /**
     * 租户详情。
     *
     * @param request 租户 id 请求
     * @return 统一响应，数据类型为 PlatformTenant
     */
    @PostMapping("/get")
    @Operation(summary = "租户详情")
    public ResponseData<PlatformTenant> get(@RequestBody TenantKeyRequest request) {
        return new ResponseData<>(tenantService.get(request));
    }

    /**
     * 更新租户。
     *
     * @param request 租户更新请求（名称/状态）
     * @return 统一响应，数据类型为 PlatformTenant
     */
    @PostMapping("/update")
    @Operation(summary = "更新租户", description = "名称/状态；重新启用时补建各集群 SA（幂等）")
    @Auditable(action = AuditAction.TENANT_UPDATE, target = "#request.id", scope = "#request.id")
    public ResponseData<PlatformTenant> update(@RequestBody TenantUpdateRequest request) {
        return new ResponseData<>(tenantService.update(request));
    }

    /**
     * 删除租户。
     *
     * @param request 租户 id 请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/delete")
    @Operation(summary = "删除租户", description = "软删除 + 清理各集群 SA / RoleBinding + 清 client 缓存")
    @Auditable(action = AuditAction.TENANT_DELETE, target = "#request.id", scope = "#request.id")
    public ResponseData<Void> delete(@RequestBody TenantKeyRequest request) {
        tenantService.delete(request);
        return new ResponseData<>();
    }

    /**
     * 重新开通租户 SA。
     *
     * @param request 租户 id 请求
     * @return 统一响应，数据类型为 PlatformTenant
     */
    @PostMapping("/provision")
    @Operation(summary = "重新开通租户 SA", description = "幂等重跑各启用集群的 SA 创建")
    @Auditable(action = AuditAction.TENANT_PROVISION, target = "#request.id", scope = "#request.id")
    public ResponseData<PlatformTenant> provision(@RequestBody TenantKeyRequest request) {
        return new ResponseData<>(tenantService.provision(request));
    }

    // ==================== 命名空间分配（给租户分配命名空间） ====================

    /**
     * 预览命名空间分配影响。
     *
     * @param request 命名空间分配请求
     * @return 统一响应，数据类型为 NamespaceAllocationService.Adoption
     */
    @Operation(summary = "预览命名空间分配影响")
    @PostMapping("/namespace/allocation-preview")
    public ResponseData<NamespaceAllocationService.Adoption> previewAllocation(@RequestBody AllocationCreateRequest request) {
        return new ResponseData<>(allocationService.preview(request));
    }

    /**
     * 标识需要重试的分配记录。
     *
     * @param id 待重试的分配记录标识
     */
    @Schema(description = "重试命名空间分配的请求")
    public record RetryAllocation(
            @Schema(description = "待重试的分配记录标识") String id) {}

    /**
     * 重试命名空间分配。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PlatformTenantNamespace
     */
    @Operation(summary = "重试命名空间分配")
    @PostMapping("/namespace/retry")
    @Auditable(action="namespace:retry-allocation",target="#request.id")
    public ResponseData<PlatformTenantNamespace> retryAllocation(@RequestBody RetryAllocation request) {
        return new ResponseData<>(allocationService.retry(request.id()));
    }

    /**
     * 分配命名空间。
     *
     * @param request 命名空间分配请求
     * @return 统一响应，数据类型为 PlatformTenantNamespace
     */
    @PostMapping("/namespace/allocate")
    @Operation(summary = "分配命名空间", description = "已有空间需确认名称和 UID。授权完成后开放访问，失败保留原分配供重试。")
    @Auditable(action = AuditAction.TENANT_NAMESPACE_ALLOCATE, target = "#request.namespace")
    public ResponseData<PlatformTenantNamespace> allocateNamespace(@RequestBody AllocationCreateRequest request) {
        return new ResponseData<>(allocationService.create(request));
    }

    /**
     * 命名空间分配列表。
     *
     * @param request 命名空间分配查询请求（条件均可选）
     * @return 封装在统一响应中的 PlatformTenantNamespace 列表
     */
    @PostMapping("/namespace/list")
    @Operation(summary = "命名空间分配列表", description = "按租户/集群过滤，均可不传（查全部）")
    public ResponseData<List<PlatformTenantNamespace>> listNamespaces(@RequestBody(required = false) AllocationQueryRequest request) {
        if (request == null) {
            request = new AllocationQueryRequest();
        }
        return new ResponseData<>(allocationService.list(request));
    }

    // ==================== 租户成员/角色管理（自管/代管一致收口） ====================
    // 端点权限已由 seed 行 ANY-of（tenant:member:manage / platform:member:manage、tenant:overview:view）放行；
    // 生效租户统一由 TenantContextResolver 裁决：自管锁定 token 租户，代管必须显式传 tenantId。

    /**
     * 加入租户成员。
     *
     * @param request 加入/列出租户成员请求（list 只用 tenantId）
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/member/add")
    @Operation(summary = "加入租户成员", description = "已存在则幂等；新成员默认授予内置角色「租户成员」")
    @Auditable(action = AuditAction.TENANT_MEMBER_ADD, target = "#request.userId")
    public ResponseData<Void> memberAdd(@RequestBody MemberAddRequest request) {
        // 令牌绑定租户时，添加成员的请求必须显式指定同一租户。
        String tid = ctx.requireContext(tokenTenantId(), request.getTenantId());
        memberSvc.addMember(tid, request.getUserId());
        return new ResponseData<>();
    }

    /**
     * 移除租户成员。
     *
     * @param request 移除租户成员请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/member/remove")
    @Operation(summary = "移除租户成员", description = "级联删除该成员在本租户的全部角色，无需先逐个回收")
    @Auditable(action = AuditAction.TENANT_MEMBER_REMOVE, target = "#request.userId")
    public ResponseData<Void> memberRemove(@RequestBody MemberRemoveRequest request) {
        // 移除成员前核对请求租户与令牌租户，平台代管也必须指定目标租户。
        String tid = ctx.requireContext(tokenTenantId(), request.getTenantId());
        memberSvc.removeMember(tid, request.getUserId());
        return new ResponseData<>();
    }

    /**
     * 授予租户角色。
     *
     * @param request 授予/回收租户成员角色请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/member/role/grant")
    @Operation(summary = "授予租户角色", description = "要求目标已是该租户成员（不变量 2）")
    @Auditable(action = AuditAction.TENANT_MEMBER_ROLE_GRANT, target = "#request.userId + ' / ' + #request.roleId")
    public ResponseData<Void> memberRoleGrant(@RequestBody MemberRoleRequest request) {
        // 授权前先确定受管租户，令牌已有租户时不允许请求改选。
        String tid = ctx.requireContext(tokenTenantId(), request.getTenantId());
        memberSvc.grantRole(tid, request.getUserId(), request.getRoleId());
        return new ResponseData<>();
    }

    /**
     * 回收租户角色。
     *
     * @param request 授予/回收租户成员角色请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/member/role/revoke")
    @Operation(summary = "回收租户角色", description = "按 (用户, 租户, 角色) 删除；不拦最后一个管理员（零管理员是合法状态）")
    @Auditable(action = AuditAction.TENANT_MEMBER_ROLE_REVOKE, target = "#request.userId + ' / ' + #request.roleId")
    public ResponseData<Void> memberRoleRevoke(@RequestBody MemberRoleRequest request) {
        // 撤权必须在核实的租户内进行，不能仅凭用户和角色 ID 定位范围。
        String tid = ctx.requireContext(tokenTenantId(), request.getTenantId());
        memberSvc.revokeRole(tid, request.getUserId(), request.getRoleId());
        return new ResponseData<>();
    }

    /**
     * 租户成员列表。
     *
     * @param request 加入/列出租户成员请求（list 只用 tenantId）
     * @return 封装在统一响应中的 TenantMemberView 列表
     */
    @PostMapping("/member/list")
    @Operation(summary = "租户成员列表", description = "含每个成员的角色 id 与 owner 标记（持有 tenant-admin）")
    public ResponseData<List<TenantMemberView>> memberList(@RequestBody MemberAddRequest request) {
        // 租户成员查询要求显式租户，已有租户身份时还要与令牌一致。
        String tid = ctx.requireContext(tokenTenantId(), request.getTenantId());
        return new ResponseData<>(memberSvc.listMembers(tid));
    }

    /** token 内租户身份（自管用户）；admin/base token 无 tenantInfo → null（代管）。 */
    private String tokenTenantId() {
        TokenUserInfo info = auth.current();
        return (info != null && info.getTenantInfo() != null) ? info.getTenantInfo().getTenantId() : null;
    }
}
