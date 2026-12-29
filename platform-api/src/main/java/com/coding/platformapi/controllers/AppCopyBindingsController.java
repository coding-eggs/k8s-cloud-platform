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
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 应用复制的管理面接口。 */
@Tag(name = "应用复制")
@RestController
@RequiredArgsConstructor
@RequestMapping("/application/copy")
public class AppCopyBindingsController {
    private final AuthContext auth;
    private final AppCopyBindings bindings;
    private final AppServiceConfigService serviceConfig;

    /**
     * 查询复制应用的资源绑定状态。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 AppCopyStatus
     */
    @Operation(summary = "查询复制应用的资源绑定状态")
    @PostMapping("/status")
    public ResponseData<AppCopyStatus> status(@RequestBody ApplicationQueryRequest request) {
        // 确认当前具备租户或平台身份后，再按生效租户查询复制目标的绑定状态。
        return new ResponseData<>(bindings.status(request.getAppId(), tenant(request.getTenantId())));
    }

    /**
     * 为复制的应用绑定目标资源并更新服务配置。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 AppServiceView
     */
    @Operation(summary = "为复制的应用绑定目标资源并更新服务配置")
    @PostMapping("/bind")
    @Auditable(action = AuditAction.APPLICATION_SERVICE_UPDATE, target = "#request.appId + '/' + #request.serviceKey")
    public ResponseData<AppServiceView> bind(@RequestBody AppCopyBindRequest request) {
        // 租户身份优先使用令牌中的租户，平台身份才使用请求指定的范围。
        String tenant = tenant(request.tenantId());
        // 将绑定选择转换为同一租户下的服务更新请求，复用服务配置的校验和保存流程。
        return new ResponseData<>(serviceConfig.update(bindings.bindRequest(request, tenant), tenant));
    }

    private String tenant(String requested) {
        if (auth.hatTenantId() == null && !auth.isPlatformSide()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少可用的租户或平台身份");
        }
        return auth.effectiveTenantId(requested);
    }
}
