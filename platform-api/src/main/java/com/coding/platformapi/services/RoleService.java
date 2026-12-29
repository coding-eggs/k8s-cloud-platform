package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.mapper.auth.PlatformRoleMapper;
import com.coding.data.mapper.auth.PlatformRolePermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.data.models.auth.PlatformRole;
import com.coding.data.models.auth.PlatformRolePermission;
import com.coding.data.models.auth.RoleScope;
import com.coding.platformapi.models.RoleCreateRequest;
import com.coding.platformapi.models.RoleUpdateRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 角色管理：自定义角色 CRUD + 权限勾选全量重存。
 *
 * <p>不变量自 2026-10-08 起是**单向**的：TENANT 角色只能持 tenant: 族；PLATFORM 角色不限
 * （理由与后果见 {@link #assertScopeMatches}）。「该角色可分配哪些权限点」由
 * {@link #assignablePermissions} 统一给出，前端不再自行按前缀过滤。
 *
 * <p>权限点 code 自 Task 4 起不再唯一（ANY-of：同一 code 对应多个 URL 行），
 * 故勾选一个 code 必须把该 code 的<b>全部</b>行都落 platform_role_permission 关联，
 * 否则运行时按行 id 闭包查询会漏掉未关联的 URL。
 */
@Service
@RequiredArgsConstructor
public class RoleService {
    private final PlatformRoleMapper roleMapper;
    private final PlatformPermissionMapper permMapper;
    private final PlatformRolePermissionMapper rpMapper;
    private final AuthorizationInvalidation invalidation;

    /** 角色列表。 */
    public List<PlatformRole> list() {
        return roleMapper.listAllActive();
    }

    /** 创建角色。 */
    public PlatformRole create(RoleCreateRequest req) {
        if (!StringUtils.hasText(req.getName()) || !StringUtils.hasText(req.getCode())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "角色名称与编码必填");
        }
        if (!RoleScope.isValid(req.getScope())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "角色族须为 PLATFORM 或 TENANT");
        }
        // platform_role.code 仍保持唯一（UNIQUE(role)），ANY-of 放宽只发生在 platform_permission.code
        if (roleMapper.selectByCode(req.getCode()) != null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "角色编码已存在");
        }
        PlatformRole r = new PlatformRole();
        r.setId(ULIDGenerator.generateULID());
        r.setName(req.getName());
        r.setCode(req.getCode());
        r.setDescription(req.getDescription());
        r.setScope(req.getScope());
        r.setBuiltIn((byte) 0);
        r.setStatus((byte) 1);
        Date now = new Date();
        r.setCreatedAt(now);
        r.setUpdatedAt(now);
        roleMapper.insert(r);
        return r;
    }

    /**
     * 只改名称与描述。code 不改（按码引用：告警默认收件人、最后管理员护栏等都按 code 找人）；
     * scope 不改（改了之后已勾的权限就可能违反 {@link #assertScopeMatches} 的不变量）。内置角色同样可改名。
     */
    public void update(RoleUpdateRequest req) {
        PlatformRole r = require(req.getId());
        if (!StringUtils.hasText(req.getName())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "角色名称必填");
        }
        PlatformRole w = new PlatformRole();
        w.setId(r.getId());
        w.setName(req.getName().trim());
        // selective 更新里 null = 不动，清空描述要写空串
        w.setDescription(StringUtils.hasText(req.getDescription()) ? req.getDescription().trim() : "");
        w.setUpdatedAt(new Date());
        roleMapper.updateByPrimaryKeySelective(w);
        invalidation.role(r.getId());
    }

    /**
     * 删除角色（内置角色拒绝）。
     *
     * @param roleId 角色标识
     */
    @Transactional
    public void delete(String roleId) {
        PlatformRole r = require(roleId);
        if (isBuiltIn(r)) {
            throw new CloudPlatformException(EnumResponseType.ROLE_BUILTIN_READONLY);
        }
        // 删除关联前先确定角色持有人，登记事务提交后要清理的授权缓存。
        invalidation.role(roleId);
        // 通过内置角色保护后，在当前事务内删除角色记录。
        roleMapper.deleteByPrimaryKey(roleId);
        // 同一事务清除该角色的权限关联，失败时与角色删除一起回滚。
        rpMapper.deleteByRoleId(roleId);
    }

    /**
     * 全量重存角色权限：先校验（存在性 + scope 不变量），后 delete + insert，同事务。
     * 校验置于任何写操作之前：非法勾选直接抛错，不出现"已清空但未写入"的中间态
     * （即便有事务兜底，fail-fast 也让审计日志与错误响应更干净）。
     * 内置角色（admin/tenant-admin）的权限集合允许 role:manage 重存，故此处不拦 built_in。
     */
    @Transactional
    public void savePermissions(String roleId, List<String> permissionCodes) {
        PlatformRole r = require(roleId);
        // 去重保序；同 code 多行（ANY-of）只解析一次
        LinkedHashSet<String> uniqueCodes = new LinkedHashSet<>(
                permissionCodes == null ? List.<String>of() : permissionCodes);
        Map<String, List<PlatformPermission>> resolved = new LinkedHashMap<>();
        for (String code : uniqueCodes) {
            List<PlatformPermission> perms = permMapper.selectAllByCode(code);
            if (perms == null || perms.isEmpty()) {
                throw new CloudPlatformException(EnumResponseType.PERMISSION_NOT_FOUND, "权限点不存在: " + code);
            }
            assertScopeMatches(r, code); // 按 code 前缀校验，一族 code 只需一次
            resolved.put(code, perms);
        }
        invalidation.role(roleId);
        // 这里全量替换角色权限。传入 null 或空集合都会清空已有的权限关联。
        rpMapper.deleteByRoleId(roleId);
        Date now = new Date();
        for (List<PlatformPermission> perms : resolved.values()) {
            for (PlatformPermission p : perms) { // code 不唯一 → 每行都落关联
                PlatformRolePermission rp = new PlatformRolePermission();
                rp.setId(ULIDGenerator.generateULID());
                rp.setRoleId(roleId);
                rp.setPermissionId(p.getId());
                rp.setCreatedAt(now);
                rpMapper.insert(rp);
            }
        }
    }

    /** 配置页回显：角色已勾选的权限 code（XML 已 distinct + 过滤软删行）。 */
    public List<String> permissionCodesOf(String roleId) {
        return rpMapper.selectPermissionCodesByRoleId(roleId);
    }

    /**
     * 该角色**可分配**的权限点行（角色管理页的勾选列表数据源，判据只此一处）。
     *
     * <p>TENANT 角色只给 tenant: 族；PLATFORM 角色给全部。判据放后端而非前端：可分配范围是
     * 授权策略，前端再写一遍必然会与本类的 savePermissions 校验漂移（此前正是如此 ——
     * 前端按 scope 前缀过滤 + 硬编码 admin 豁免，与后端 assertScopeMatches 各写一份）。
     */
    public List<PlatformPermission> assignablePermissions(String roleId) {
        PlatformRole r = require(roleId);
        List<PlatformPermission> all = permMapper.selectAllActive();
        if (!RoleScope.TENANT.name().equals(r.getScope())) {
            return all; // PLATFORM：两族都可
        }
        return all.stream()
                .filter(p -> p.getCode() != null && p.getCode().startsWith("tenant:"))
                .toList();
    }

    /** 租户角色仅允许 tenant: 权限。平台角色可获授两类权限，切入租户后只能执行该租户业务操作。 */
    private void assertScopeMatches(PlatformRole r, String permCode) {
        if (RoleScope.TENANT.name().equals(r.getScope()) && !permCode.startsWith("tenant:")) {
            throw new CloudPlatformException(EnumResponseType.ROLE_SCOPE_MISMATCH, "租户角色只能勾选 tenant: 权限: " + permCode);
        }
    }

    private boolean isBuiltIn(PlatformRole r) {
        return r.getBuiltIn() != null && r.getBuiltIn() == 1;
    }

    private PlatformRole require(String id) {
        PlatformRole r = roleMapper.selectByPrimaryKey(id);
        if (r == null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "角色不存在");
        }
        return r;
    }
}
