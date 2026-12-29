package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ObjectDiagnostics;

import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.models.k8s.dto.WorkloadRevisionDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.metrics.dto.MetricSeriesResponse;
import com.coding.platformapi.metrics.dto.WorkloadMetricsRequest;
import com.coding.platformapi.models.WorkloadImageRequest;
import com.coding.platformapi.models.WorkloadMeshToggleRequest;
import com.coding.platformapi.models.WorkloadObservabilityRequest;
import com.coding.platformapi.models.WorkloadRollbackRequest;
import com.coding.platformapi.services.WorkloadService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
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

/**
 * 资源管理 - 工作负载（Deployment/StatefulSet/DaemonSet，kind 区分）。
 * <p>本层只做 HTTP 绑定与 {@link ResponseData} 包装；§5 硬约束校验、暴露端口 join、跨 kind 查找与
 * k8s-server 调用在 {@link WorkloadService}（分层约定见 docs/development/backend-layering.md）。
 */
@Tag(name = "资源管理-工作负载", description = "命名空间内工作负载 Deployment/StatefulSet/DaemonSet")
@RestController
@RequestMapping("/workloads")
@RequiredArgsConstructor
public class WorkloadController {

    private final WorkloadService workloadService;
    private final MetricsService metricsService;

    /**
     * 读取当前对象的创建、调度和运行事件。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param kind 资源种类
     * @param uid 对象唯一标识
     * @return 统一响应，数据类型为 ObjectDiagnostics
     */
    @GetMapping("/{name}/diagnostics")
    @Operation(summary = "读取当前对象的创建、调度和运行事件")
    public ResponseData<ObjectDiagnostics> diagnostics(@PathVariable String name,
            @RequestParam String tenantId, @RequestParam String clusterId, @RequestParam String namespace,
            @RequestParam String kind, @RequestParam String uid) {
        return new ResponseData<>(workloadService.diagnostics(new ObjectDiagnostics.Query(
                tenantId, clusterId, namespace, kind, name, uid)));
    }

    /**
     * 列出工作负载（三种 kind 合并）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 WorkloadDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出工作负载（三种 kind 合并）")
    public ResponseData<List<WorkloadDTO>> list(@RequestBody WorkloadDTO body) {
        return new ResponseData<>(workloadService.list(body));
    }

    /**
     * 查询工作负载（跨 kind 查找）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询工作负载（跨 kind 查找）")
    public ResponseData<WorkloadDTO> get(@PathVariable String name,
                                         @RequestParam String tenantId,
                                         @RequestParam String clusterId,
                                         @RequestParam String namespace) {
        return new ResponseData<>(workloadService.get(dto(name, tenantId, clusterId, namespace)));
    }

    /**
     * 查询工作负载 YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询工作负载 YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        return new ResponseData<>(workloadService.yaml(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建工作负载（kind 在 body）。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping
    @Operation(summary = "创建工作负载（kind 在 body）")
    @Auditable(action = AuditAction.WORKLOAD_CREATE)
    public ResponseData<WorkloadDTO> create(@RequestBody WorkloadDTO body) {
        return new ResponseData<>(workloadService.create(body));
    }

    /**
     * 更新工作负载（整 spec 替换，保留 selector/name）。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新工作负载（整 spec 替换，保留 selector/name）")
    @Auditable(action = AuditAction.WORKLOAD_UPDATE)
    public ResponseData<WorkloadDTO> update(@PathVariable String name, @RequestBody WorkloadDTO body) {
        body.setName(name);
        return new ResponseData<>(workloadService.update(body));
    }

    /**
     * 删除工作负载（跨 kind 查找）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除工作负载（跨 kind 查找）")
    @Auditable(action = AuditAction.WORKLOAD_DELETE)
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        workloadService.delete(name, tenantId, clusterId, namespace);
        return new ResponseData<>();
    }

    /**
     * 暂停/恢复 Deployment 更新（body.paused）。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/pause")
    @Operation(summary = "暂停/恢复 Deployment 更新（body.paused）")
    @Auditable(action = AuditAction.WORKLOAD_PAUSE)
    public ResponseData<WorkloadDTO> pause(@PathVariable String name, @RequestBody WorkloadDTO body) {
        body.setName(name);
        return new ResponseData<>(workloadService.pause(body));
    }

    /**
     * 切换工作负载 ambient 开关（pod template 的 istio.io/dataplane-mode / istio.io/use-waypoint）。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/mesh-toggle")
    @Operation(summary = "切换工作负载 ambient 开关（pod template 的 istio.io/dataplane-mode / istio.io/use-waypoint）",
            description = "只改这两个保留 label，其余字段取线上现值回写；两个字段各自独立三态：不传=不动、空串=移除、有值=覆写。"
                    + "改的是 pod template → 触发滚动更新，存量 Pod 需重建才带新 label。")
    @Auditable(action = AuditAction.WORKLOAD_TOGGLE_MESH)
    public ResponseData<WorkloadDTO> meshToggle(@PathVariable String name, @RequestBody WorkloadMeshToggleRequest body) {
        body.setName(name);
        return new ResponseData<>(workloadService.meshToggle(body));
    }

    /**
     * 开/关工作负载的 OTel 可观测接入。
     *
     * @param name 目标名称
     * @param body 工作负载可观测接入（语言 + 追踪/日志开关）
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/observability")
    @Operation(summary = "开/关工作负载的 OTel 可观测接入",
            description = "只改 pod template 的 instrumentation.opentelemetry.io/inject-* 注解与主容器的 "
                    + "OTEL_SERVICE_NAME，其余字段取线上现值回写；语言只支持 java / python；"
                    + "追踪与日志都关闭时移除注入注解。改的是 pod template → 触发滚动更新。")
    @Auditable(action = AuditAction.WORKLOAD_TOGGLE_OBSERVABILITY)
    public ResponseData<WorkloadDTO> observability(@PathVariable String name,
                                                   @RequestBody WorkloadObservabilityRequest body) {
        body.setName(name);
        return new ResponseData<>(workloadService.observability(body));
    }

    // ===== 列表页行内动作（改镜像 / 历史版本 / 回滚）=====

    /**
     * 改一个容器的镜像（直接发版）。
     *
     * @param name 目标名称
     * @param body 工作负载改镜像请求
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/image")
    @Operation(summary = "改一个容器的镜像（直接发版）",
            description = "只改该容器的 image，其余字段取线上现值回写（未建模字段不丢）；改的是 pod template → 触发滚动更新。"
                    + "op 管理（ownerReferences 非空）的工作负载由前端禁用入口，与「编辑」「ambient 开关」同口径。")
    @Auditable(action = AuditAction.WORKLOAD_UPDATE_IMAGE)
    public ResponseData<WorkloadDTO> updateImage(@PathVariable String name, @RequestBody WorkloadImageRequest body) {
        return new ResponseData<>(workloadService.updateImage(name, body));
    }

    /**
     * 历史版本列表（新→旧）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param kind 列表中选定的工作负载类型
     * @param uid 列表中选定的工作负载 UID
     * @return 封装在统一响应中的 WorkloadRevisionDTO 列表
     */
    @GetMapping("/{name}/revisions")
    @Operation(summary = "历史版本列表（新→旧）",
            description = "仅返回指定类型和 UID 所属的唯一版本。Deployment 取 ReplicaSet，其他两种取 ControllerRevision。"
                    + "current = 当前生效版本。历史里可能没有平台记录的变更说明（平台不写 change-cause 注解）。")
    public ResponseData<List<WorkloadRevisionDTO>> revisions(
            @PathVariable String name, @RequestParam(required = false) String tenantId,
            @RequestParam String clusterId, @RequestParam String namespace,
            @Parameter(description = "工作负载类型，deployment、statefulset 或 daemonset") @RequestParam String kind,
            @Parameter(description = "工作负载列表返回的对象 UID") @RequestParam String uid) {
        // 将列表选中的实例身份与访问范围一起传递，避免只按工作负载名称查询历史。
        return new ResponseData<>(workloadService.revisions(name, tenantId, clusterId, namespace, kind, uid));
    }

    /**
     * 回滚到指定版本。
     *
     * @param name 目标名称
     * @param body 工作负载回滚请求
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/rollback")
    @Operation(summary = "回滚到指定版本",
            description = "按历史查询时的类型和 UID 定位工作负载，使用目标版本的 Pod 模板触发滚动更新。对象已重建或版本不唯一时拒绝回滚。")
    @Auditable(action = AuditAction.WORKLOAD_ROLLBACK)
    public ResponseData<WorkloadDTO> rollback(@PathVariable String name, @RequestBody WorkloadRollbackRequest body) {
        return new ResponseData<>(workloadService.rollback(name, body));
    }

    // ===== 监控指标（4 个，委托 MetricsService；clusterName 由 clusterId 查库解析）=====

    /**
     * 工作负载 CPU 用量（核）。
     *
     * @param name 目标名称
     * @param req 工作负载/Pod 指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/{name}/metrics/cpu")
    @Operation(summary = "工作负载 CPU 用量（核）")
    public ResponseData<MetricSeriesResponse> cpuMetrics(@PathVariable String name, @RequestBody WorkloadMetricsRequest req) {
        req.setName(name);
        return new ResponseData<>(metricsService.workloadCpu(req));
    }

    /**
     * 工作负载内存用量（字节）。
     *
     * @param name 目标名称
     * @param req 工作负载/Pod 指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/{name}/metrics/memory")
    @Operation(summary = "工作负载内存用量（字节）")
    public ResponseData<MetricSeriesResponse> memoryMetrics(@PathVariable String name, @RequestBody WorkloadMetricsRequest req) {
        req.setName(name);
        return new ResponseData<>(metricsService.workloadMemory(req));
    }

    /**
     * 工作负载网络 IO（字节/秒，RX/TX 两条线）。
     *
     * @param name 目标名称
     * @param req 工作负载/Pod 指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/{name}/metrics/network")
    @Operation(summary = "工作负载网络 IO（字节/秒，RX/TX 两条线）")
    public ResponseData<MetricSeriesResponse> networkMetrics(@PathVariable String name, @RequestBody WorkloadMetricsRequest req) {
        req.setName(name);
        return new ResponseData<>(metricsService.workloadNetwork(req));
    }

    /**
     * 工作负载磁盘 IO（字节/秒，读/写 两条线）。
     *
     * @param name 目标名称
     * @param req 工作负载/Pod 指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/{name}/metrics/disk")
    @Operation(summary = "工作负载磁盘 IO（字节/秒，读/写 两条线）")
    public ResponseData<MetricSeriesResponse> diskMetrics(@PathVariable String name, @RequestBody WorkloadMetricsRequest req) {
        req.setName(name);
        return new ResponseData<>(metricsService.workloadDisk(req));
    }

    /**查询 DTO：apiPath 内置于 DTO（供 get 跨 kind 查找用） */
    private WorkloadDTO dto(String name, String tenantId, String clusterId, String namespace) {
        WorkloadDTO d = new WorkloadDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

}
