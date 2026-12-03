package com.coding.platformapi.controllers;

import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.services.AppMonitoringService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AppMonitoringController {
    public record Request(String appId, String tenantId, int hours) {}
    private final AuthContext auth;
    private final AppMonitoringService service;

    @PostMapping("/application/monitor")
    public ResponseData<AppMonitoringService.View> monitor(@RequestBody Request request) {
        if (auth.hatTenantId() == null && !auth.isPlatformSide()) {
            throw new com.coding.common.exception.CloudPlatformException(com.coding.common.exception.EnumResponseType.ERROR, "缺少可用的租户或平台身份");
        }
        return new ResponseData<>(service.monitor(request.appId(), auth.effectiveTenantId(request.tenantId()), request.hours()));
    }
}
