package com.coding.platformapi.controllers;

import com.coding.common.components.permission.PermissionRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.platformapi.models.PermissionGroup;
import com.coding.platformapi.models.PermissionKeyRequest;
import com.coding.platformapi.models.PermissionMatchRequest;
import com.coding.platformapi.models.PermissionMatchResponse;
import com.coding.platformapi.models.PermissionPointRequest;
import com.coding.platformapi.services.PermissionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 权限点目录 + CRUD 与热加载（list 鉴权 platform:role:read；写操作 platform:role:manage，
 * 见 V2026_09_27_1__permission_manage.sql 端点行）。
 * 本层只做 HTTP 绑定；读/写/热加载全在 {@link PermissionService}（分层约定见 docs/development/backend-layering.md）。
 */
@Tag(name = "权限点管理", description = "权限点目录 + CRUD（写前裸端点校验）+ 运行时规则热加载")
@Slf4j
@RestController
@RequestMapping("/permission")
@RequiredArgsConstructor
public class PermissionController {

    private final PermissionService permissionService;
    private final StringRedisTemplate redis;

    public enum Refresh { NOT_REQUIRED, NOTIFIED, PENDING }
    public record Created(@JsonUnwrapped PlatformPermission permission, Refresh refresh) {}

    // PermissionRowWriter has committed before the service returns. A broadcast is not an acknowledgement.
    private Refresh notifyGateways(boolean changed) {
        if (!changed) {
            return Refresh.NOT_REQUIRED;
        }
        try {
            Long listeners = redis.convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
            if (listeners != null && listeners > 0) {
                return Refresh.NOTIFIED;
            }
            log.warn("没有网关订阅权限规则刷新通知，将由定时任务补偿");
        } catch (RuntimeException e) {
            log.error("发布接口权限刷新通知失败，将由网关定时重载", e);
        }
        return Refresh.PENDING;
    }

    @Operation(summary = "权限点目录")
    @PostMapping("/list")
    public ResponseData<List<PlatformPermission>> list() {
        return new ResponseData<>(permissionService.list());
    }

    @Operation(summary = "权限点目录（按 code 分组，供折叠列表）")
    @PostMapping("/catalog")
    public ResponseData<List<PermissionGroup>> catalog() {
        return new ResponseData<>(permissionService.catalog());
    }

    @Operation(summary = "按实际 URL 反查权限覆盖（与运行时判权同口径）")
    @PostMapping("/match")
    public ResponseData<PermissionMatchResponse> match(@RequestBody PermissionMatchRequest r) {
        return new ResponseData<>(permissionService.match(r));
    }

    @Operation(summary = "新建权限点（写前裸端点校验，提交后通知网关刷新）")
    @PostMapping("/create")
    @Auditable(action = AuditAction.PERMISSION_CREATE, target = "#r.code")
    public ResponseData<Created> create(@RequestBody PermissionPointRequest r) {
        PlatformPermission row = permissionService.create(r);
        return new ResponseData<>(new Created(row, notifyGateways("API".equals(row.getDomain()))));
    }

    @Operation(summary = "编辑权限点（全量重存该行）")
    @PostMapping("/update")
    @Auditable(action = AuditAction.PERMISSION_UPDATE, target = "#r.code")
    public ResponseData<Refresh> update(@RequestBody PermissionPointRequest r) {
        return new ResponseData<>(notifyGateways(permissionService.update(r)));
    }

    @Operation(summary = "删除权限点（软删；端点唯一覆盖行被裸端点保护拒绝）")
    @PostMapping("/delete")
    @Auditable(action = AuditAction.PERMISSION_DELETE, target = "#r.id")
    public ResponseData<Refresh> delete(@RequestBody PermissionKeyRequest r) {
        return new ResponseData<>(notifyGateways(permissionService.delete(r.getId())));
    }

    @Operation(summary = "重载运行时授权规则（SQL 直接改库后的对齐入口；通知所有网关刷新）")
    @PostMapping("/reload")
    @Auditable(action = AuditAction.PERMISSION_RELOAD)
    public ResponseData<Refresh> reload() {
        permissionService.reload();
        return new ResponseData<>(notifyGateways(true));
    }
}
