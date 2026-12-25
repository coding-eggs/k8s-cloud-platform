package com.coding.k8sserver.controllers.namespace;

import com.coding.common.models.k8s.dto.ObjectDiagnostics;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.ObjectDiagnosticsService;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "资源诊断")
@RestController
@RequiredArgsConstructor
public class ObjectDiagnosticsController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final KubernetesClientFactory clients;
    private final ObjectDiagnosticsService diagnostics;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.TENANT; }

    @Operation(summary = "查询资源事件与诊断提示")
    @PostMapping("/object-diagnostics")
    public ResponseData<ObjectDiagnostics> read(@RequestBody ObjectDiagnostics.Query query) {
        if (query.namespace() == null || query.namespace().isBlank()) {
            throw new IllegalArgumentException("请选择命名空间");
        }
        ResourceAccessResolver.AccessContext ctx =
                access.resolveNamespacedAccess(query.tenantId(),query.clusterId(),query.namespace());
        KubernetesClient client =
                ctx.adminMode() ? clients.getAdminClient(query.clusterId()) : clients.getTenantClient(query.clusterId(),ctx.tenantId());
        return new ResponseData<>(diagnostics.read(client,query));
    }
}
