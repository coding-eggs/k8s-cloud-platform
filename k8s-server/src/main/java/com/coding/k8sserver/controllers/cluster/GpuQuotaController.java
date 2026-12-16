package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/components/gpu-quotas")
@RequiredArgsConstructor
public class GpuQuotaController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final GpuQuotaManagement management;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseData<String> invalidPolicy(RuntimeException failure) {
        return new ResponseData<>(com.coding.common.exception.EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION.getCode(),
                failure.getMessage(),null);
    }

    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(management.read(query));
    }

    @PostMapping("/apply")
    public ResponseData<View> apply(@RequestBody Change change) {
        access.assertClusterAccess(change.clusterId());
        return new ResponseData<>(management.apply(change));
    }

    @PostMapping("/refresh-admission")
    public ResponseData<Boolean> refresh(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        management.refreshAdmission(query.clusterId());
        return new ResponseData<>(Boolean.TRUE);
    }

    @PostMapping("/disable-admission")
    public ResponseData<View> disable(@RequestBody Change change) {
        access.assertClusterAccess(change.clusterId());
        return new ResponseData<>(management.disableAdmission(change));
    }

    @PostMapping("/enable-admission")
    public ResponseData<View> enable(@RequestBody Change change) {
        access.assertClusterAccess(change.clusterId());
        return new ResponseData<>(management.enableAdmission(change));
    }
}
