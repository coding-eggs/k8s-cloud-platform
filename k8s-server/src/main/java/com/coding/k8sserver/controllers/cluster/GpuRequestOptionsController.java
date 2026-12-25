package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Query;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "命名空间 GPU 申请")
@RestController
@RequiredArgsConstructor
public class GpuRequestOptionsController implements AccessBoundaryAware {
    private final GpuQuotaManagement management;
    private final ResourceAccessResolver access;
    private final NamespaceRequestMapper requests;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.UPSTREAM; }

    @Operation(summary = "查询命名空间可申请的 GPU 规格")
    @PostMapping("/namespace-gpu-options")
    public ResponseData<GpuRequestOptions> options(@RequestBody Query query) {
        if (query.namespace() == null) {
            if (requests.clusterChoices().stream().noneMatch(c -> c.clusterId().equals(query.clusterId()))) {
                throw new IllegalArgumentException("目标集群不可用");
            }
        } else {
            access.resolveNamespacedAccessOrPlatform(null,query.clusterId(),query.namespace());
        }
        return new ResponseData<>(management.options(query));
    }
}
