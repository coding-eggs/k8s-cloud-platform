package com.coding.k8sserver.controllers.namespace;

import com.coding.common.models.k8s.dto.ObjectDiagnostics;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.ObjectDiagnosticsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class ObjectDiagnosticsController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final KubernetesClientFactory clients;
    private final ObjectDiagnosticsService diagnostics;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.TENANT; }

    @PostMapping("/object-diagnostics")
    public ResponseData<ObjectDiagnostics> read(@RequestBody ObjectDiagnostics.Query query) {
        if (query.namespace() == null || query.namespace().isBlank()) {
            throw new IllegalArgumentException("请选择命名空间");
        }
        var ctx = access.resolveNamespacedAccess(query.tenantId(),query.clusterId(),query.namespace());
        var client = ctx.adminMode() ? clients.getAdminClient(query.clusterId()) : clients.getTenantClient(query.clusterId(),ctx.tenantId());
        return new ResponseData<>(diagnostics.read(client,query));
    }
}
