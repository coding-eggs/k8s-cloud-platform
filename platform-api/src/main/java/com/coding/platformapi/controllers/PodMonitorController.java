package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.PodMonitorDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.models.PodMonitorKeyRequest;
import com.coding.platformapi.services.PodMonitorService;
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
 * 资源管理 - PodMonitor（CRD，集群未装 Prometheus Operator 时透传 404）。
 * <p>本层只做 HTTP 绑定与 {@link ResponseData} 包装；podRef → matchLabels 的绑定解析与 k8s-server
 * 调用在 {@link PodMonitorService}（分层约定见 docs/development/backend-layering.md）。
 */
@Tag(name = "资源管理-PodMonitor", description = "命名空间内 PodMonitor")
@RestController
@RequestMapping("/podmonitors")
@RequiredArgsConstructor
public class PodMonitorController {

    private final PodMonitorService pmService;

    /**
     * 列出 PodMonitor。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 PodMonitorDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出 PodMonitor")
    public ResponseData<List<PodMonitorDTO>> list(@RequestBody PodMonitorDTO body) {
        return new ResponseData<>(pmService.list(body));
    }

    /**
     * 拉取 Relabeling/MetricRelabeling 的 sourceLabels 候选（编辑态，来自集群 Prometheus discovery；不可达返回空）。
     *
     * @param req PodMonitor 定位：集群 + 命名空间 + 名称（Prometheus discovery 查询用）
     * @return 统一响应，数据类型为 Map&lt;String, List&lt;String&gt;&gt
     */
    @PostMapping("/relabel-labels")
    @Operation(summary = "拉取 Relabeling/MetricRelabeling 的 sourceLabels 候选（编辑态，来自集群 Prometheus discovery；不可达返回空）")
    public ResponseData<Map<String, List<String>>> relabelLabels(@RequestBody PodMonitorKeyRequest req) {
        return new ResponseData<>(pmService.relabelLabels(req.getClusterId(), req.getNamespace(), req.getName()));
    }

    /**
     * 拉取 MetricRelabeling 的 __name__（指标名）候选（编辑态，scoped 到本 PM 活跃 target；无 target/不可达返回空）。
     *
     * @param req PodMonitor 定位：集群 + 命名空间 + 名称（Prometheus discovery 查询用）
     * @return 封装在统一响应中的 String 列表
     */
    @PostMapping("/metric-names")
    @Operation(summary = "拉取 MetricRelabeling 的 __name__（指标名）候选（编辑态，scoped 到本 PM 活跃 target；无 target/不可达返回空）")
    public ResponseData<List<String>> metricNames(@RequestBody PodMonitorKeyRequest req) {
        return new ResponseData<>(pmService.metricNames(req.getClusterId(), req.getNamespace(), req.getName()));
    }

    /**
     * 查询 PodMonitor。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 PodMonitorDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询 PodMonitor")
    public ResponseData<PodMonitorDTO> get(@PathVariable String name,
                                           @RequestParam String tenantId,
                                           @RequestParam String clusterId,
                                           @RequestParam String namespace) {
        return new ResponseData<>(pmService.get(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 PodMonitor YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询 PodMonitor YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        return new ResponseData<>(pmService.yaml(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建 PodMonitor。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 PodMonitorDTO
     */
    @PostMapping
    @Operation(summary = "创建 PodMonitor")
    @Auditable(action = AuditAction.PODMONITOR_CREATE)
    public ResponseData<PodMonitorDTO> create(@RequestBody PodMonitorDTO body) {
        return new ResponseData<>(pmService.create(body));
    }

    /**
     * 更新 PodMonitor。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 PodMonitorDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新 PodMonitor")
    @Auditable(action = AuditAction.PODMONITOR_UPDATE)
    public ResponseData<PodMonitorDTO> update(@PathVariable String name, @RequestBody PodMonitorDTO body) {
        body.setName(name);
        return new ResponseData<>(pmService.update(body));
    }

    /**
     * 删除 PodMonitor。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除 PodMonitor")
    @Auditable(action = AuditAction.PODMONITOR_DELETE)
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        pmService.delete(name, tenantId, clusterId, namespace);
        return new ResponseData<>();
    }

}
