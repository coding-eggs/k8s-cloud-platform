package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.CertificateAllocationGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 添加首位普通成员时，租户自管与平台代管都要核对 CA。只返回检查结果。 */
@Tag(name = "租户成员变更检查")
@RestController
@RequiredArgsConstructor
public class NamespaceMembershipCheckController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final CertificateAllocationGuard caGuard;

    /** 声明本控制器采用 TENANT 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.TENANT;
    }

    /**
     * 检查租户成员变更涉及的 CA 签名密钥。
     *
     * @param tenantId 租户标识
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "检查租户成员变更涉及的 CA 签名密钥")
    @PostMapping("/namespace/check-ca-membership")
    public ResponseData<Void> checkCaMembership(@RequestParam("tenantId") String tenantId) {
        // 检查签名密钥前先核对调用方是否有权访问目标租户。
        access.assertTenantOrPlatform(tenantId);
        caGuard.checkMembership(tenantId);
        return new ResponseData<>();
    }
}
