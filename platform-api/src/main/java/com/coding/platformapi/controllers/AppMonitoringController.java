package com.coding.platformapi.controllers;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.services.AppMonitoringService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 应用监控的管理面接口。 */
@Tag(name = "应用监控")
@RestController
@RequiredArgsConstructor
public class AppMonitoringController {
    /**
     * 按应用、租户和小时范围查询监控数据。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     * @param hours 查询时间跨度（小时）
     */
    public record Request(String appId, String tenantId, int hours) {}
    private final AuthContext auth;
    private final AppMonitoringService service;

    /**
     * 按时间范围查询应用监控数据。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 AppMonitoringService.View
     */
    @Operation(summary = "按时间范围查询应用监控数据")
    @PostMapping("/application/monitor")
    public ResponseData<AppMonitoringService.View> monitor(@RequestBody Request request) {
        if (auth.hatTenantId() == null && !auth.isPlatformSide()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少可用的租户或平台身份");
        }
        return new ResponseData<>(service.monitor(request.appId(), auth.effectiveTenantId(request.tenantId()), request.hours()));
    }
}
