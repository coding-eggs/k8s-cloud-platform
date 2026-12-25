package com.coding.platformapi.controllers;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.models.system.ResponseData;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.services.NamespaceRequestService;
import com.coding.platformapi.metrics.ExpansionUsageService;
import com.coding.platformapi.services.NamespaceRequestService.Recovery;
import com.coding.platformapi.services.NamespaceRequestService.Review;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@Tag(name = "命名空间申请与回收")
@RestController
@RequestMapping("/namespace-requests")
@RequiredArgsConstructor
public class NamespaceRequestController {
    private final NamespaceRequestService requests;
    private final ExpansionUsageService usage;

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseData<String> invalidRequest(IllegalArgumentException e) {
        return new ResponseData<>(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION.getCode(),e.getMessage(),null);
    }

    @Operation(summary = "查询命名空间申请可选的 GPU 规格")
    @PostMapping("/gpu-options")
    public ResponseData<GpuRequestOptions> gpuOptions(
            @RequestBody NamespaceRequestService.GpuScope scope) {
        return new ResponseData<>(requests.gpuOptions(scope));
    }

    @Operation(summary = "查询待审批申请的 GPU 配置选项")
    @PostMapping("/review-gpu")
    public ResponseData<GpuRequestOptions> reviewGpu(@RequestParam String requestId) {
        return new ResponseData<>(requests.reviewGpu(requestId));
    }

    @Operation(summary = "查询扩容前的资源用量与配额")
    @PostMapping("/usage")
    @Auditable(action="namespace:usage",target="#allocationId")
    public ResponseData<ExpansionUsageService.Comparison> usage(@RequestParam String allocationId,
                                                                @RequestParam ExpansionUsageService.Part part) {
        return new ResponseData<>(usage.tenant(allocationId, part));
    }

    @Operation(summary = "对比申请配额和当前资源用量")
    @PostMapping("/review-usage")
    @Auditable(action="namespace:review-usage",target="#requestId")
    public ResponseData<ExpansionUsageService.Comparison> reviewUsage(@RequestParam String requestId,
                                                                      @RequestParam ExpansionUsageService.Part part) {
        return new ResponseData<>(usage.review(requestId, part));
    }

    @Operation(summary = "查询即将到期的命名空间")
    @PostMapping("/reminders")
    public ResponseData<List<PlatformTenantNamespace>> reminders() {
        return new ResponseData<>(requests.reminders());
    }

    @Operation(summary = "列出可申请命名空间的集群")
    @PostMapping("/clusters")
    public ResponseData<List<NamespaceRequestMapper.ClusterChoice>> clusters() {
        return new ResponseData<>(requests.clusterChoices());
    }

    @Operation(summary = "提交命名空间申请")
    @PostMapping("/submit")
    @Auditable(action="namespace:request",target="#request.namespace")
    public ResponseData<Void> submit(@RequestBody NamespaceRequest request) {
        requests.submit(request);
        return new ResponseData<>();
    }
    @Operation(summary = "查询我提交的命名空间申请")
    @PostMapping("/mine")
    public ResponseData<List<NamespaceRequest>> mine() { return new ResponseData<>(requests.mine()); }

    @Operation(summary = "查询租户申请记录或平台审批队列", description = "指定 tenantId 时查询该租户的申请；未指定时查询平台审批队列，pendingOnly 控制是否只返回待处理记录。")
    @PostMapping("/list")
    public ResponseData<List<NamespaceRequest>> list(@RequestParam(required = false) String tenantId,
                                                     @RequestParam(defaultValue = "true") boolean pendingOnly) {
        return new ResponseData<>(tenantId == null ? requests.reviewQueue(pendingOnly) : requests.list(tenantId));
    }

    @Operation(summary = "审批命名空间申请")
    @PostMapping("/review")
    @Auditable(action="namespace:review",target="#review.id")
    public ResponseData<NamespaceRequest> review(@RequestBody Review review) {
        return new ResponseData<>(requests.review(review));
    }
    @Operation(summary = "撤回命名空间申请")
    @PostMapping("/withdraw")
    @Auditable(action="namespace:withdraw",target="#id")
    public ResponseData<NamespaceRequest> withdraw(@RequestParam String id) {
        return new ResponseData<>(requests.withdraw(id));
    }

    @Operation(summary = "查询命名空间回收队列")
    @PostMapping("/recovery-list")
    public ResponseData<List<NamespaceRequestMapper.RecoveryRow>> recoveryList() {
        return new ResponseData<>(requests.recoveryQueue());
    }

    @Operation(summary = "预览命名空间回收影响")
    @PostMapping("/preview")
    public ResponseData<NamespaceRecoveryPreview> preview(@RequestBody Recovery recovery) {
        return new ResponseData<>(requests.preview(recovery));
    }
    @Operation(summary = "重试命名空间生命周期操作")
    @PostMapping("/retry")
    @Auditable(action="namespace:retry",target="#recovery.allocationId")
    public ResponseData<Void> retry(@RequestBody Recovery recovery) {
        requests.retry(recovery);
        return new ResponseData<>();
    }

    @Operation(summary = "恢复已停用的命名空间")
    @PostMapping("/restore")
    @Auditable(action="namespace:restore",target="#recovery.allocationId")
    public ResponseData<Void> restore(@RequestBody Recovery recovery) {
        requests.restore(recovery);
        return new ResponseData<>();
    }

    @Operation(summary = "停用命名空间")
    @PostMapping("/stop")
    @Auditable(action="namespace:stop",target="#recovery.allocationId")
    public ResponseData<Void> stop(@RequestBody Recovery recovery) {
        requests.reclaim(recovery,false);
        return new ResponseData<>();
    }
    @Operation(summary = "删除命名空间并回收分配")
    @PostMapping("/delete")
    @Auditable(action="namespace:destroy",target="#recovery.allocationId")
    public ResponseData<Void> delete(@RequestBody Recovery recovery) {
        requests.reclaim(recovery,true);
        return new ResponseData<>();
    }
}
