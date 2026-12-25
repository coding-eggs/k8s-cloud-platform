package com.coding.k8sserver.controllers.cluster;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.dto.admin.AdminNamespaceKeyRequest;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.services.CertificateAllocationGuard;
import com.coding.k8sserver.services.K8sProvisioningService;
import com.coding.k8sserver.services.NamespaceAllocationLabels;
import com.coding.k8sserver.services.NamespaceRecoveryWorker;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
    private final NamespaceRecoveryWorker recovery;

    private final NamespaceAllocationLabels allocationLabels;

    /**
     * 补齐命名空间的分配标识。
     *
     * @param allocationId 命名空间分配记录标识
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "补齐命名空间的分配标识")
    @PostMapping("/allocation-label")
    public ResponseData<Void> label(@RequestParam String allocationId) {
        allocationLabels.ensure(allocationId);
        return new ResponseData<>();
    }

    /**
     * 指明要重试的分配记录及生命周期阶段。
     *
     * @param allocationId 命名空间分配记录标识
     * @param lifecycle 重试涉及的生命周期信息
     */
    @Schema(description = "按分配记录和生命周期阶段重试命名空间操作的请求")
    public record Retry(
            @Schema(description = "命名空间分配记录标识") String allocationId,
            @Schema(description = "重试涉及的生命周期信息") String lifecycle) {}

    /**
     * 重试命名空间回收或恢复操作。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "重试命名空间回收或恢复操作")
    @PostMapping("/recovery-retry")
    public ResponseData<Void> retry(@RequestBody Retry request) {
        recovery.retry(request.allocationId(), request.lifecycle());
        return new ResponseData<>();
    }

    /**
     * 检查命名空间是否存放 CA 签名密钥。
     *
     * @param req 命名空间定位请求：集群 + 命名空间名（删除等定向操作）
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "检查命名空间是否存放 CA 签名密钥")
    @PostMapping("/check-ca-storage")
    public ResponseData<Void> checkCaStorage(@RequestBody AdminNamespaceKeyRequest req) {
        caGuard.checkNamespace(req.getClusterId(), req.getNamespace());
        return new ResponseData<>();
    }

    /**
     * 查询命名空间 UID。
     *
     * @param req 命名空间定位请求：集群 + 命名空间名（删除等定向操作）
     * @return 接口返回的文本及响应状态
     */
    @Operation(summary = "查询命名空间 UID")
    @PostMapping("/uid")
    public ResponseData<String> uid(@RequestBody AdminNamespaceKeyRequest req) {
        return new ResponseData<>(provisioning.namespaceUid(req.getClusterId(), req.getNamespace()));
    }

    /**
     * 预览回收命名空间涉及的资源。
     *
     * @param req 命名空间定位请求：集群 + 命名空间名（删除等定向操作）
     * @return 统一响应，数据类型为 NamespaceRecoveryPreview
     */
    @Operation(summary = "预览回收命名空间涉及的资源")
    @PostMapping("/recovery-preview")
    public ResponseData<NamespaceRecoveryPreview> preview(@RequestBody AdminNamespaceKeyRequest req) {
        return new ResponseData<>(provisioning.recoveryPreview(req.getClusterId(), req.getNamespace()));
    }

    /**
     * 指定目标集群和命名空间的操作请求。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param requestId 请求标识
     * @param expectedUid 用于核对命名空间身份的 UID
     */
    @Schema(description = "按集群和命名空间定位申请并核对资源身份的请求")
    public record RequestNamespace(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "请求标识") String requestId,
            @Schema(description = "用于核对命名空间身份的 UID") String expectedUid) {}

    /**
     * 按申请创建命名空间并返回 UID。
     *
     * @param req 请求参数
     * @return 接口返回的文本及响应状态
     */
    @Operation(summary = "按申请创建命名空间并返回 UID")
    @PostMapping("/create-for-request")
    public ResponseData<String> createForRequest(@RequestBody RequestNamespace req) {
        return new ResponseData<>(provisioning.ensureRequestedNamespace(req.clusterId(), req.namespace(), req.requestId(), req.expectedUid()));
    }

    /**
     * 创建命名空间（幂等）。
     *
     * @param req 命名空间定位请求：集群 + 命名空间名（删除等定向操作）
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/create")
    @Operation(summary = "创建命名空间（幂等）", description = "不存在则创建并打 managed-by 标签；已存在直接返回")
    public ResponseData<Void> create(@RequestBody AdminNamespaceKeyRequest req) {
        provisioning.ensureNamespace(req.getClusterId(), req.getNamespace());
        return new ResponseData<>();
    }

}
