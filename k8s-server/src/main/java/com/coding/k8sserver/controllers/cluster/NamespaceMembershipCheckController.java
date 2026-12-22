package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.CertificateAllocationGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 添加首位普通成员时，租户自管与平台代管都要核对 CA。只返回检查结果。 */
@RestController
@RequiredArgsConstructor
public class NamespaceMembershipCheckController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final CertificateAllocationGuard caGuard;

    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.TENANT;
    }

    @PostMapping("/namespace/check-ca-membership")
    public ResponseData<Void> checkCaMembership(@RequestParam("tenantId") String tenantId) {
        access.assertTenantOrPlatform(tenantId);
        caGuard.checkMembership(tenantId);
        return new ResponseData<>();
    }
}
