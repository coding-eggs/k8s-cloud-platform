package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.components.jwt.PermissionAuthorityNames;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.models.AppCopyRequest;
import com.coding.platformapi.models.ApplicationView;
import com.coding.platformapi.services.AppCopyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 应用复制的管理面接口。 */
@Tag(name = "应用复制")
@RestController
@RequiredArgsConstructor
@RequestMapping("/application/copy")
public class ApplicationCopyController {
    private final AppCopyService copy;
    private final AuthContext auth;

    /**
     * 从当前线上快照复制为同租户的目标应用草稿。
     *
     * @param request 请求参数
     * @param authentication 当前认证信息
     * @return 统一响应，数据类型为 ApplicationView
     */
    @PostMapping("/create")
    @Auditable(action = AuditAction.APPLICATION_COPY, target = "#request.appId + '@' + #request.releaseNo + ' → ' + #request.name")
    @Operation(summary = "从当前线上快照复制为同租户的目标应用草稿")
    public ResponseData<ApplicationView> create(@RequestBody AppCopyRequest request, Authentication authentication) {
        // 路由权限登记检查创建权限；读来源与写目标两项权限必须同时持有。
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                .noneMatch(PermissionAuthorityNames.perm("tenant:application:read")::equals)) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT, "缺少来源应用读取权限");
        }
        if (auth.hatTenantId() == null && !auth.isPlatformSide()) {
            throw new CloudPlatformException(EnumResponseType.TOKEN_TENANT_MISSING);
        }
        TokenUserInfo me = auth.current();
        // 来源读取权限通过后，以当前用户名和生效租户创建副本。
        return new ResponseData<>(copy.create(request, auth.effectiveTenantId(request.tenantId()), me.getUsername()));
    }
}
