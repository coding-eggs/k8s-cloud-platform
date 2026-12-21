package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.admin.AdminNamespaceKeyRequest;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.services.CertificateAllocationGuard;
import com.coding.k8sserver.services.K8sProvisioningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 平台管理域 - 命名空间（/namespace/create）：幂等建 ns（provisioning / 分配流程用）。
 * 本类声明 AccessBoundary.PLATFORM：BoundaryAuthorizationManager 要求调用方持有 PLATFORM_SCOPE（不透传租户上下文）。
 * 命名空间的列 / 取 / 建 / 改 / 删 / yaml 走一等公民边界 /namespaces，不在本类。
 */
@Tag(name = "平台管理域-命名空间", description = "命名空间幂等创建")
@RestController
@RequestMapping("/namespace")
@RequiredArgsConstructor
public class NamespaceAdminController implements AccessBoundaryAware {

    /**平台侧端点：{@code BoundaryAuthorizationManager} 要求调用方持有 PLATFORM_SCOPE，与挂载路径无关。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }


    private final K8sProvisioningService provisioning;

    private final CertificateAllocationGuard caGuard;
    private final com.coding.k8sserver.services.NamespaceRecoveryWorker recovery;

    private final com.coding.k8sserver.services.NamespaceAllocationLabels allocationLabels;

    @PostMapping("/allocation-label")
    public ResponseData<Void> label(@org.springframework.web.bind.annotation.RequestParam String allocationId) {
        allocationLabels.ensure(allocationId);
        return new ResponseData<>();
    }

    public record Retry(String allocationId, String lifecycle) {}

    @PostMapping("/recovery-retry")
    public ResponseData<Void> retry(@RequestBody Retry request) {
        recovery.retry(request.allocationId(), request.lifecycle());
        return new ResponseData<>();
    }

    @PostMapping("/check-ca-storage")
    public ResponseData<Void> checkCaStorage(@RequestBody AdminNamespaceKeyRequest req) {
        caGuard.checkNamespace(req.getClusterId(), req.getNamespace());
        return new ResponseData<>();
    }

    @PostMapping("/check-ca-membership")
    public ResponseData<Void> checkCaMembership(@org.springframework.web.bind.annotation.RequestParam("tenantId") String tenantId) {
        caGuard.checkMembership(tenantId);
        return new ResponseData<>();
    }

    @PostMapping("/uid")
    public ResponseData<String> uid(@RequestBody AdminNamespaceKeyRequest req) {
        return new ResponseData<>(provisioning.namespaceUid(req.getClusterId(), req.getNamespace()));
    }

    @PostMapping("/recovery-preview")
    public ResponseData<com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview> preview(@RequestBody AdminNamespaceKeyRequest req) {
        return new ResponseData<>(provisioning.recoveryPreview(req.getClusterId(), req.getNamespace()));
    }

    public record RequestNamespace(String clusterId, String namespace, String requestId, String expectedUid) {}

    @PostMapping("/create-for-request")
    public ResponseData<String> createForRequest(@RequestBody RequestNamespace req) {
        return new ResponseData<>(provisioning.ensureRequestedNamespace(req.clusterId(), req.namespace(), req.requestId(), req.expectedUid()));
    }

    @PostMapping("/create")
    @Operation(summary = "创建命名空间（幂等）", description = "不存在则创建并打 managed-by 标签；已存在直接返回")
    public ResponseData<Void> create(@RequestBody AdminNamespaceKeyRequest req) {
        provisioning.ensureNamespace(req.getClusterId(), req.getNamespace());
        return new ResponseData<>();
    }

}
