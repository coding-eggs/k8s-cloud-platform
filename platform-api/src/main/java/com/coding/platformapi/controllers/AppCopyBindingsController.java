package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.models.AppCopyBindRequest;
import com.coding.platformapi.models.AppCopyStatus;
import com.coding.platformapi.models.AppServiceView;
import com.coding.platformapi.models.ApplicationQueryRequest;
import com.coding.platformapi.services.AppCopyBindings;
import com.coding.platformapi.services.AppServiceConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/application/copy")
public class AppCopyBindingsController {
    private final AuthContext auth;
    private final AppCopyBindings bindings;
    private final AppServiceConfigService serviceConfig;

    @PostMapping("/status")
    public ResponseData<AppCopyStatus> status(@RequestBody ApplicationQueryRequest request) {
        return new ResponseData<>(bindings.status(request.getAppId(), tenant(request.getTenantId())));
    }

    @PostMapping("/bind")
    @Auditable(action = AuditAction.APPLICATION_SERVICE_UPDATE, target = "#request.appId + '/' + #request.serviceKey")
    public ResponseData<AppServiceView> bind(@RequestBody AppCopyBindRequest request) {
        String tenant = tenant(request.tenantId());
        return new ResponseData<>(serviceConfig.update(bindings.bindRequest(request, tenant), tenant));
    }

    private String tenant(String requested) {
        if (auth.hatTenantId() == null && !auth.isPlatformSide()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少可用的租户或平台身份");
        }
        return auth.effectiveTenantId(requested);
    }
}
