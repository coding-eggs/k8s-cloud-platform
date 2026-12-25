package com.coding.k8sserver.controllers.gateway;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 上游已核对租户在该集群有有效分配。这里只向 Gateway 编辑器提供候选字段。 */
@Tag(name = "GatewayClass 引用")
@RestController
@RequiredArgsConstructor
@RequestMapping("/gatewayclasses")
public class GatewayClassRefsController implements AccessBoundaryAware {
    private final KubernetesOperationsFactory operationsFactory;
    private final ResourceAccessResolver accessResolver;

    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    @Operation(summary = "列出可供 Gateway 引用的 GatewayClass")
    @PostMapping("/refs")
    public ResponseData<List<GatewayClassDTO>> refs(@RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        ClusterOperations<GatewayClassDTO> ops =
                operationsFactory.getClusterOperation(ResourceType.GATEWAY_CLASS, clusterId);
        return new ResponseData<>(ops.list(null, null).stream().map(source -> {
            GatewayClassDTO ref = new GatewayClassDTO();
            ref.setName(source.getName());
            ref.setControllerName(source.getControllerName());
            ref.setDescription(source.getDescription());
            return ref;
        }).toList());
    }
}
