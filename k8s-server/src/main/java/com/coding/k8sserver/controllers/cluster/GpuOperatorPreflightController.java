package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.CoreV1NodeOperations;
import com.coding.k8score.operations.core.GpuOperatorPreflight;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "GPU Operator 安装预检")
@RestController
@RequestMapping("/components/gpu-operator")
public class GpuOperatorPreflightController implements AccessBoundaryAware {
    private final KubernetesClientFactory clientFactory;
    private final ResourceAccessResolver accessResolver;

    public GpuOperatorPreflightController(KubernetesClientFactory clientFactory, ResourceAccessResolver accessResolver) {
        this.clientFactory = clientFactory;
        this.accessResolver = accessResolver;
    }

    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }

    @GetMapping("/preflight")
    @Operation(summary = "读取 NVIDIA GPU Operator 安装条件和集群组件归属")
    public ResponseData<GpuOperatorPreflightDTO> preflight(@RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        CoreV1NodeOperations nodes = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
        return new ResponseData<>(new GpuOperatorPreflight(client, nodes).inspect(clusterId));
    }
}
