package com.coding.platformapi.controllers;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.platformapi.services.NamespaceRequestService;
import com.coding.platformapi.metrics.ExpansionUsageService;
import com.coding.platformapi.services.NamespaceRequestService.Recovery;
import com.coding.platformapi.services.NamespaceRequestService.Review;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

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

    @PostMapping("/gpu-options")
    public ResponseData<GpuRequestOptions> gpuOptions(
            @RequestBody NamespaceRequestService.GpuScope scope) {
        return new ResponseData<>(requests.gpuOptions(scope));
    }

    @PostMapping("/review-gpu")
    public ResponseData<GpuRequestOptions> reviewGpu(@RequestParam String requestId) {
        return new ResponseData<>(requests.reviewGpu(requestId));
    }

    @PostMapping("/usage")
    @Auditable(action="namespace:usage",target="#allocationId")
    public ResponseData<ExpansionUsageService.Comparison> usage(@RequestParam String allocationId,
                                                                @RequestParam ExpansionUsageService.Part part) {
        return new ResponseData<>(usage.tenant(allocationId, part));
    }

    @PostMapping("/review-usage")
    @Auditable(action="namespace:review-usage",target="#requestId")
    public ResponseData<ExpansionUsageService.Comparison> reviewUsage(@RequestParam String requestId,
                                                                      @RequestParam ExpansionUsageService.Part part) {
        return new ResponseData<>(usage.review(requestId, part));
    }

    @PostMapping("/reminders")
    public ResponseData<List<com.coding.data.models.auth.PlatformTenantNamespace>> reminders() {
        return new ResponseData<>(requests.reminders());
    }

    @PostMapping("/clusters")
    public ResponseData<List<com.coding.data.mapper.auth.NamespaceRequestMapper.ClusterChoice>> clusters() {
        return new ResponseData<>(requests.clusterChoices());
    }

    @PostMapping("/submit")
    @Auditable(action="namespace:request",target="#request.namespace")
    public ResponseData<Void> submit(@RequestBody NamespaceRequest request) {
        requests.submit(request);
        return new ResponseData<>();
    }
    @PostMapping("/mine")
    public ResponseData<List<NamespaceRequest>> mine() { return new ResponseData<>(requests.mine()); }

    @PostMapping("/list")
    public ResponseData<List<NamespaceRequest>> list(@RequestParam(required = false) String tenantId,
                                                     @RequestParam(defaultValue = "true") boolean pendingOnly) {
        return new ResponseData<>(tenantId == null ? requests.reviewQueue(pendingOnly) : requests.list(tenantId));
    }

    @PostMapping("/review")
    @Auditable(action="namespace:review",target="#review.id")
    public ResponseData<NamespaceRequest> review(@RequestBody Review review) {
        return new ResponseData<>(requests.review(review));
    }
    @PostMapping("/withdraw")
    @Auditable(action="namespace:withdraw",target="#id")
    public ResponseData<NamespaceRequest> withdraw(@RequestParam String id) {
        return new ResponseData<>(requests.withdraw(id));
    }

    @PostMapping("/recovery-list")
    public ResponseData<List<com.coding.data.mapper.auth.NamespaceRequestMapper.RecoveryRow>> recoveryList() {
        return new ResponseData<>(requests.recoveryQueue());
    }

    @PostMapping("/preview")
    public ResponseData<NamespaceRecoveryPreview> preview(@RequestBody Recovery recovery) {
        return new ResponseData<>(requests.preview(recovery));
    }
    @PostMapping("/retry")
    @Auditable(action="namespace:retry",target="#recovery.allocationId")
    public ResponseData<Void> retry(@RequestBody Recovery recovery) {
        requests.retry(recovery);
        return new ResponseData<>();
    }

    @PostMapping("/restore")
    @Auditable(action="namespace:restore",target="#recovery.allocationId")
    public ResponseData<Void> restore(@RequestBody Recovery recovery) {
        requests.restore(recovery);
        return new ResponseData<>();
    }

    @PostMapping("/stop")
    @Auditable(action="namespace:stop",target="#recovery.allocationId")
    public ResponseData<Void> stop(@RequestBody Recovery recovery) {
        requests.reclaim(recovery,false);
        return new ResponseData<>();
    }
    @PostMapping("/delete")
    @Auditable(action="namespace:destroy",target="#recovery.allocationId")
    public ResponseData<Void> delete(@RequestBody Recovery recovery) {
        requests.reclaim(recovery,true);
        return new ResponseData<>();
    }
}
