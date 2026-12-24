package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Query;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class GpuRequestOptionsController implements AccessBoundaryAware {
    private final GpuQuotaManagement management;
    private final ResourceAccessResolver access;
    private final NamespaceRequestMapper requests;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.UPSTREAM; }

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
