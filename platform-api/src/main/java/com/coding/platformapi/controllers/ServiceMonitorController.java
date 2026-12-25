package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.ServiceMonitorDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.models.ServiceMonitorKeyRequest;
import com.coding.platformapi.services.ServiceMonitorService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 资源管理 - ServiceMonitor（CRD，集群未装 Prometheus Operator 时透传 404）。
 * <p>本层只做 HTTP 绑定与 {@link ResponseData} 包装；serviceRef → matchLabels 的绑定解析与 k8s-server
 * 调用在 {@link ServiceMonitorService}（分层约定见 docs/development/backend-layering.md）。
 */
@Tag(name = "资源管理-ServiceMonitor", description = "命名空间内 ServiceMonitor")
@RestController
@RequestMapping("/servicemonitors")
@RequiredArgsConstructor
public class ServiceMonitorController {

    private final ServiceMonitorService smService;

    /**
     * 列出 ServiceMonitor。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 ServiceMonitorDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出 ServiceMonitor")
    public ResponseData<List<ServiceMonitorDTO>> list(@RequestBody ServiceMonitorDTO body) {
        return new ResponseData<>(smService.list(body));
    }

    /**
     * 拉取 Relabeling/MetricRelabeling 的 sourceLabels 候选（编辑态，来自集群 Prometheus discovery；不可达返回空）。
     *
     * @param req 请求参数
     * @return 统一响应，数据类型为 Map&lt;String, List&lt;String&gt;&gt
     */
    @PostMapping("/relabel-labels")
    @Operation(summary = "拉取 Relabeling/MetricRelabeling 的 sourceLabels 候选（编辑态，来自集群 Prometheus discovery；不可达返回空）")
    public ResponseData<Map<String, List<String>>> relabelLabels(@RequestBody ServiceMonitorKeyRequest req) {
        return new ResponseData<>(smService.relabelLabels(req.getClusterId(), req.getNamespace(), req.getName()));
    }

    /**
     * 拉取 MetricRelabeling 的 __name__（指标名）候选（编辑态，scoped 到本 SM 活跃 target；无 target/不可达返回空）。
     *
     * @param req 请求参数
     * @return 封装在统一响应中的 String 列表
     */
    @PostMapping("/metric-names")
    @Operation(summary = "拉取 MetricRelabeling 的 __name__（指标名）候选（编辑态，scoped 到本 SM 活跃 target；无 target/不可达返回空）")
    public ResponseData<List<String>> metricNames(@RequestBody ServiceMonitorKeyRequest req) {
        return new ResponseData<>(smService.metricNames(req.getClusterId(), req.getNamespace(), req.getName()));
    }

    /**
     * 查询 ServiceMonitor。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 ServiceMonitorDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询 ServiceMonitor")
    public ResponseData<ServiceMonitorDTO> get(@PathVariable String name,
                                               @RequestParam String tenantId,
                                               @RequestParam String clusterId,
                                               @RequestParam String namespace) {
        return new ResponseData<>(smService.get(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 ServiceMonitor YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询 ServiceMonitor YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        return new ResponseData<>(smService.yaml(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建 ServiceMonitor。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 ServiceMonitorDTO
     */
    @PostMapping
    @Operation(summary = "创建 ServiceMonitor")
    @Auditable(action = AuditAction.SERVICEMONITOR_CREATE)
    public ResponseData<ServiceMonitorDTO> create(@RequestBody ServiceMonitorDTO body) {
        return new ResponseData<>(smService.create(body));
    }

    /**
     * 更新 ServiceMonitor。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 ServiceMonitorDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新 ServiceMonitor")
    @Auditable(action = AuditAction.SERVICEMONITOR_UPDATE)
    public ResponseData<ServiceMonitorDTO> update(@PathVariable String name, @RequestBody ServiceMonitorDTO body) {
        body.setName(name);
        return new ResponseData<>(smService.update(body));
    }

    /**
     * 删除 ServiceMonitor。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除 ServiceMonitor")
    @Auditable(action = AuditAction.SERVICEMONITOR_DELETE)
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        smService.delete(name, tenantId, clusterId, namespace);
        return new ResponseData<>();
    }

}
