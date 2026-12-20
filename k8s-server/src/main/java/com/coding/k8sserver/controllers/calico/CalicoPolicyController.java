package com.coding.k8sserver.controllers.calico;

import com.coding.common.models.k8s.CalicoPolicyKind;
import com.coding.common.models.k8s.dto.CalicoPolicyResourceDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.calico.CalicoPolicyOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 更新和删除必须携带原资源版本，所有权以实际资源为准。 */
@Tag(name = "集群域-Calico 全局网络策略和主机端点")
@RestController
@RequestMapping("/calico/{resource:globalnetworkpolicy|hostendpoint}")
@RequiredArgsConstructor
public class CalicoPolicyController implements AccessBoundaryAware {
    private final KubernetesOperationsFactory operationsFactory;
    private final ResourceAccessResolver accessResolver;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    private CalicoPolicyOperations ops(String clusterId, String resource) {
        accessResolver.assertClusterAccess(clusterId);
        return operationsFactory.getCalicoPolicyOperation(clusterId, CalicoPolicyKind.fromSegment(resource));
    }

    @PostMapping("/list")
    @Operation(summary = "列出资源")
    public ResponseData<List<CalicoPolicyResourceDTO>> list(@PathVariable String resource,
            @RequestBody CalicoPolicyResourceDTO query) {
        return new ResponseData<>(ops(query.getClusterId(), resource).list(query.getLabelSelector()));
    }

    @GetMapping("/{name}")
    @Operation(summary = "查看资源详情")
    public ResponseData<CalicoPolicyResourceDTO> get(@PathVariable String resource,
            @PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(ops(clusterId, resource).get(name));
    }

    @GetMapping("/{name}/yaml")
    @Operation(summary = "查看资源 YAML")
    public ResponseData<String> yaml(@PathVariable String resource,
            @PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(ops(clusterId, resource).yaml(name));
    }

    @PostMapping
    @Operation(summary = "创建资源")
    public ResponseData<CalicoPolicyResourceDTO> create(@PathVariable String resource,
            @RequestParam String clusterId, @RequestBody CalicoPolicyResourceDTO body) {
        return new ResponseData<>(ops(clusterId, resource).create(body));
    }

    @PutMapping("/{name}")
    @Operation(summary = "修改资源")
    public ResponseData<CalicoPolicyResourceDTO> update(@PathVariable String resource, @PathVariable String name,
            @RequestParam String clusterId, @RequestBody CalicoPolicyResourceDTO body) {
        return new ResponseData<>(ops(clusterId, resource).update(name, body));
    }

    @DeleteMapping("/{name}")
    @Operation(summary = "按版本删除手动管理的资源")
    public ResponseData<Void> delete(@PathVariable String resource, @PathVariable String name,
            @RequestParam String clusterId, @RequestParam String resourceVersion) {
        ops(clusterId, resource).delete(name, resourceVersion);
        return new ResponseData<>();
    }
}
