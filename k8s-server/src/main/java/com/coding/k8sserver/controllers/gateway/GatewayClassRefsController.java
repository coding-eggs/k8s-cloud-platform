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

    /** 声明本控制器采用 UPSTREAM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    /**
     * 列出可供 Gateway 引用的 GatewayClass。
     *
     * @param clusterId 目标集群标识
     * @return 封装在统一响应中的 GatewayClassDTO 列表
     */
    @Operation(summary = "列出可供 Gateway 引用的 GatewayClass")
    @PostMapping("/refs")
    public ResponseData<List<GatewayClassDTO>> refs(@RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        ClusterOperations<GatewayClassDTO> ops =
                operationsFactory.getClusterOperation(ResourceType.GATEWAY_CLASS, clusterId);
        // 候选列表仅保留名称、控制器和说明，不返回完整 GatewayClass 配置。
        return new ResponseData<>(ops.list(null, null).stream().map(source -> {
            GatewayClassDTO ref = new GatewayClassDTO();
            ref.setName(source.getName());
            ref.setControllerName(source.getControllerName());
            ref.setDescription(source.getDescription());
            return ref;
        }).toList());
    }
}
