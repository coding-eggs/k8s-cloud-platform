package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.models.AppPromotionRequest;
import com.coding.platformapi.services.AppPromotionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 环境晋级的管理面接口。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/application/promotion")
@Tag(name = "环境晋级")
public class ApplicationPromotionController {
    private final AppPromotionService promotion;
    private final AuthContext auth;

    /**
     * 同租户可选目标和历史发布镜像。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 AppPromotionService.Options
     */
    @PostMapping("/options")
    @Operation(summary = "同租户可选目标和历史发布镜像")
    public ResponseData<AppPromotionService.Options> options(@RequestBody AppPromotionRequest request) {
        // 按生效租户限定晋级时可选择的应用范围。
        return new ResponseData<>(promotion.options(request, auth.effectiveTenantId(request.tenantId())));
    }

    /**
     * 预览目标环境镜像与绑定，校验和试渲染。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 AppPromotionService.Preview
     */
    @PostMapping("/preview")
    @Operation(summary = "预览目标环境镜像与绑定，校验和试渲染")
    public ResponseData<AppPromotionService.Preview> preview(@RequestBody AppPromotionRequest request) {
        // 用当前身份确定的租户校验来源和目标，预览本次晋级影响。
        return new ResponseData<>(promotion.preview(request, auth.effectiveTenantId(request.tenantId())));
    }

    /**
     * 创建目标环境发布并返回执行 ID。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 Long
     */
    @PostMapping("/create")
    @Auditable(action = AuditAction.APPLICATION_PROMOTION, target = "#request.appId + '@' + #request.releaseNo + ' → ' + #request.targetAppId")
    @Operation(summary = "创建目标环境发布并返回执行 ID")
    public ResponseData<Long> create(@RequestBody AppPromotionRequest request) {
        TokenUserInfo user = auth.current();
        // 晋级范围优先取令牌租户，操作人取当前用户名，缺失时记录为 unknown。
        return new ResponseData<>(promotion.create(request, auth.effectiveTenantId(request.tenantId()),
                user == null ? "unknown" : user.getUsername()));
    }
}
