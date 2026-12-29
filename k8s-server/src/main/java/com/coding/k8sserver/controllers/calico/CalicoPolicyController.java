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

    /** 声明本控制器采用 PLATFORM 访问边界，供端点授权检查使用。 */
    @Override public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    private CalicoPolicyOperations ops(String clusterId, String resource) {
        accessResolver.assertClusterAccess(clusterId);
        // 先将路径段解析为支持的策略类型，再选择对应的集群资源操作。
        return operationsFactory.getCalicoPolicyOperation(clusterId, CalicoPolicyKind.fromSegment(resource));
    }

    /**
     * 列出资源。
     *
     * @param resource 目标资源
     * @param query 查询条件
     * @return 封装在统一响应中的 CalicoPolicyResourceDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出资源")
    public ResponseData<List<CalicoPolicyResourceDTO>> list(@PathVariable String resource,
            @RequestBody CalicoPolicyResourceDTO query) {
        return new ResponseData<>(ops(query.getClusterId(), resource).list(query.getLabelSelector()));
    }

    /**
     * 查看资源详情。
     *
     * @param resource 目标资源
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查看资源详情")
    public ResponseData<CalicoPolicyResourceDTO> get(@PathVariable String resource,
            @PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(ops(clusterId, resource).get(name));
    }

    /**
     * 查看资源 YAML。
     *
     * @param resource 目标资源
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查看资源 YAML")
    public ResponseData<String> yaml(@PathVariable String resource,
            @PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(ops(clusterId, resource).yaml(name));
    }

    /**
     * 创建资源。
     *
     * @param resource 目标资源
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @PostMapping
    @Operation(summary = "创建资源")
    public ResponseData<CalicoPolicyResourceDTO> create(@PathVariable String resource,
            @RequestParam String clusterId, @RequestBody CalicoPolicyResourceDTO body) {
        return new ResponseData<>(ops(clusterId, resource).create(body));
    }

    /**
     * 修改资源。
     *
     * @param resource 目标资源
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "修改资源")
    public ResponseData<CalicoPolicyResourceDTO> update(@PathVariable String resource, @PathVariable String name,
            @RequestParam String clusterId, @RequestBody CalicoPolicyResourceDTO body) {
        return new ResponseData<>(ops(clusterId, resource).update(name, body));
    }

    /**
     * 按版本删除手动管理的资源。
     *
     * @param resource 目标资源
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param resourceVersion 资源版本
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "按版本删除手动管理的资源")
    public ResponseData<Void> delete(@PathVariable String resource, @PathVariable String name,
            @RequestParam String clusterId, @RequestParam String resourceVersion) {
        ops(clusterId, resource).delete(name, resourceVersion);
        return new ResponseData<>();
    }
}
