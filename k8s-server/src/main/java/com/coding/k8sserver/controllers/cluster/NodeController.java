package com.coding.k8sserver.controllers.cluster;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.FailureDiagnostics;
import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import io.fabric8.kubernetes.client.KubernetesClientException;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.k8score.operations.core.GpuDeviceClassOperations;
import com.coding.k8score.operations.core.GpuDeviceClassCleanup;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.common.models.k8s.dto.NodeDrainResultDTO;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO;
import com.coding.common.models.k8s.dto.NodeEventDTO;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.common.models.k8s.dto.PodDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.operations.core.CoreV1NodeOperations;
import com.coding.k8score.operations.core.DrainOption;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.PodLogQuery;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.TimeTailPrettyLoggable;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;

/**
 * 集群域 - Node（平台侧，边界=平台已注册该集群）。
 * <p>节点非标准 CRUD（无 create/delete）：list/get/yaml + cordon/uncordon/drain/label-taint/podstats/pods/events。
 * K8s 语义全在 {@link CoreV1NodeOperations}，本类只做边界校验 + 委托。
 */
@Tag(name = "集群域-Node", description = "节点管理（平台侧，边界=集群注册表）")
@RestController
@RequestMapping("/nodes")
public class NodeController implements AccessBoundaryAware {

    /**平台侧端点：{@code BoundaryAuthorizationManager} 要求调用方持有 PLATFORM_SCOPE，与挂载路径无关。
     *  本类是集群级的，"有 tenantInfo 就走租户逻辑"对节点不成立（节点没有租户维度）。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }


    private final KubernetesOperationsFactory operationsFactory;
    private final ResourceAccessResolver accessResolver;
    private final KubernetesClientFactory clientFactory;

    public NodeController(KubernetesOperationsFactory operationsFactory, ResourceAccessResolver accessResolver,
                          KubernetesClientFactory clientFactory) {
        this.operationsFactory = operationsFactory;
        this.accessResolver = accessResolver;
        this.clientFactory = clientFactory;
    }

    /**
     * 列出节点（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 NodeDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出节点（body 传 clusterId/labelSelector）")
    public ResponseData<List<NodeDTO>> list(@RequestBody NodeDTO body) {
        String clusterId = body.getClusterId();
        accessResolver.assertClusterAccess(clusterId);
        List<NodeDTO> items = ops(clusterId).list(body.getLabelSelector(), body.getFieldSelector());
        items.forEach(i -> i.setClusterId(clusterId));
        return new ResponseData<>(items);
    }

    /**
     * 查询集群 GPU 资源清单。
     *
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 GpuDeviceClass.Inventory
     */
    @Operation(summary = "查询集群 GPU 资源清单")
    @PostMapping("/gpu-inventory")
    public ResponseData<GpuDeviceClass.Inventory> gpuInventory(@RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        GpuDeviceClass.Inventory inventory = ops(clusterId).gpuInventory();
        inventory.nodes().forEach(node -> node.setClusterId(clusterId));
        return new ResponseData<>(inventory);
    }

    /**
     * 查询 GPU DeviceClass 详情。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 GpuDeviceClass.Detail
     */
    @Operation(summary = "查询 GPU DeviceClass 详情")
    @PostMapping("/gpu-device-class/detail")
    public ResponseData<GpuDeviceClass.Detail> deviceClass(@RequestBody GpuDeviceClass.Query query) {
        accessResolver.assertClusterAccess(query.clusterId());
        KubernetesClient client = clientFactory.getAdminClient(query.clusterId());
        // 以本次观察到的 GPU 供给为基准，检查指定规格对应的 DeviceClass。
        return new ResponseData<>(GpuDeviceClassOperations.detail(client, GpuQuotaRules.observe(client), query.specId()));
    }

    /**
     * 检查 GPU DeviceClass 是否可以删除。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 GpuDeviceClass.Check
     */
    @Operation(summary = "检查 GPU DeviceClass 是否可以删除")
    @PostMapping("/gpu-device-class/check")
    public ResponseData<GpuDeviceClass.Check> checkDeviceClass(@RequestBody GpuDeviceClass.Query query) {
        accessResolver.assertClusterAccess(query.clusterId());
        KubernetesClient client = clientFactory.getAdminClient(query.clusterId());
        try {
            return new ResponseData<>(GpuDeviceClassCleanup.check(client, query.specId()));
        } catch (BusinessValidationException e) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, e.getMessage());
        } catch (IllegalArgumentException technical) {
            throw FailureDiagnostics.technical(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "DeviceClass 检查失败，请刷新设备目录", technical);
        }
    }

    /**
     * 删除指定的 GPU DeviceClass。
     *
     * @param query 查询条件
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "删除指定的 GPU DeviceClass")
    @PostMapping("/gpu-device-class/delete")
    public ResponseData<Void> deleteDeviceClass(@RequestBody GpuDeviceClass.Delete query) {
        accessResolver.assertClusterAccess(query.clusterId());
        KubernetesClient client = clientFactory.getAdminClient(query.clusterId());
        try {
            GpuDeviceClassCleanup.delete(client, query);
        } catch (BusinessValidationException e) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, e.getMessage());
        } catch (IllegalArgumentException technical) {
            throw FailureDiagnostics.technical(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "DeviceClass 删除失败，请核对设备目录和依赖状态", technical);
        } catch (KubernetesClientException e) {
            // 只对冲突或资源已不存在的情况执行后续处理，其他错误向上传递。
            if (e.getCode() != 409 && e.getCode() != 404) {
                throw e;
            }
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "DeviceClass 已更新或删除，请刷新目录后重新检查");
        }
        return new ResponseData<>();
    }

    /**
     * 为 GPU 规格补建缺失的 DeviceClass。
     *
     * @param query 查询条件
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "为 GPU 规格补建缺失的 DeviceClass")
    @PostMapping("/gpu-device-class/repair")
    public ResponseData<Void> repairDeviceClass(@RequestBody GpuDeviceClass.Query query) {
        accessResolver.assertClusterAccess(query.clusterId());
        KubernetesClient client = clientFactory.getAdminClient(query.clusterId());
        // 重新确认供给，复用验收与配额的仅创建逻辑。并发同名对象必须重新核对归属及选择器。
        GpuQuotaRules.observe(client).ensureClass(client, query.specId());
        return new ResponseData<>();
    }

    /**
     * 查询节点。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 NodeDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询节点")
    public ResponseData<NodeDTO> get(@PathVariable String name, @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        NodeDTO item = ops(clusterId).get(name);
        if (item != null) {
            item.setClusterId(clusterId);
        }
        return new ResponseData<>(item);
    }

    /**
     * 查询节点 YAML（只读）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询节点 YAML（只读）")
    public ResponseData<String> yaml(@PathVariable String name, @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        return new ResponseData<>(ops(clusterId).yaml(name));
    }

    /**
     * 标记节点不可调度。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 NodeDTO
     */
    @PostMapping("/cordon")
    @Operation(summary = "标记节点不可调度")
    public ResponseData<NodeDTO> cordon(@RequestBody NodeDTO body) {
        accessResolver.assertClusterAccess(body.getClusterId());
        return new ResponseData<>(ops(body.getClusterId()).cordon(body.getName()));
    }

    /**
     * 标记节点可调度。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 NodeDTO
     */
    @PostMapping("/uncordon")
    @Operation(summary = "标记节点可调度")
    public ResponseData<NodeDTO> uncordon(@RequestBody NodeDTO body) {
        accessResolver.assertClusterAccess(body.getClusterId());
        return new ResponseData<>(ops(body.getClusterId()).uncordon(body.getName()));
    }

    /**
     * 更新节点标签 + Taint（整体替换）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param req 节点标签 + Taint 更新请求
     * @return 统一响应，数据类型为 NodeDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新节点标签 + Taint（整体替换）")
    public ResponseData<NodeDTO> updateLabelsTaints(@PathVariable String name, @RequestParam String clusterId,
                                                    @RequestBody NodeLabelTaintRequest req) {
        accessResolver.assertClusterAccess(clusterId);
        return new ResponseData<>(ops(clusterId).updateLabelsTaints(name, req.getLabels(), req.getTaints()));
    }

    /**
     * 预览节点驱逐影响。
     *
     * @param req 节点 drain 请求
     * @return 统一响应，数据类型为 NodeDrainPreviewDTO
     */
    @PostMapping("/drain-preview")
    @Operation(summary = "预览节点驱逐影响")
    public ResponseData<NodeDrainPreviewDTO> preview(@RequestBody NodeDrainRequest req) {
        accessResolver.assertClusterAccess(req.getClusterId());
        // 按与执行相同的规则解析开关，预览只估算影响，不提交驱逐。
        return new ResponseData<>(ops(req.getClusterId()).preview(req.getName(), drainOptions(req)));
    }

    /**
     * 驱逐节点 Pod（保留 DaemonSet/静态/mirror）。
     *
     * @param req 节点 drain 请求
     * @return 统一响应，数据类型为 NodeDrainResultDTO
     */
    @PostMapping("/drain")
    @Operation(summary = "驱逐节点 Pod（保留 DaemonSet/静态/mirror）")
    public ResponseData<NodeDrainResultDTO> drain(@RequestBody NodeDrainRequest req) {
        accessResolver.assertClusterAccess(req.getClusterId());
        // 执行时重新读取节点上的 Pod，按本次请求明确开启的选项处理。
        return new ResponseData<>(ops(req.getClusterId()).drain(req.getName(), drainOptions(req)));
    }

    /** 两个开关独立生效。请求未提供字段或显式传入 null 时，保持对应选项关闭。 */
    private static EnumSet<DrainOption> drainOptions(NodeDrainRequest req) {
        EnumSet<DrainOption> options = EnumSet.noneOf(DrainOption.class);
        if (Boolean.TRUE.equals(req.getDeleteEmptyDir())) {
            options.add(DrainOption.ALLOW_EMPTY_DIR);
        }
        if (Boolean.TRUE.equals(req.getForce())) {
            options.add(DrainOption.FORCE_ON_PDB);
        }
        return options;
    }

    /**
     * 按节点聚合实际 Pod 数 + requests（列表页用）。
     *
     * @param clusterId 目标集群标识
     * @return 封装在统一响应中的 NodePodStatDTO 列表
     */
    @GetMapping("/podstats")
    @Operation(summary = "按节点聚合实际 Pod 数 + requests（列表页用）")
    public ResponseData<List<NodePodStatDTO>> podstats(@RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        return new ResponseData<>(ops(clusterId).listPodStats());
    }

    /**
     * 单节点 Pod 统计：数量 + requests / limits + 状态分桶（节点概览用）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 NodePodStatDTO
     */
    @GetMapping("/{name}/podstat")
    @Operation(summary = "单节点 Pod 统计：数量 + requests / limits + 状态分桶（节点概览用）")
    public ResponseData<NodePodStatDTO> podstat(@PathVariable String name, @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        return new ResponseData<>(ops(clusterId).podStat(name));
    }

    /**
     * 列出节点上的 Pod（按 spec.nodeName，跨命名空间）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param podName Pod 名称
     * @return 封装在统一响应中的 PodDTO 列表
     */
    @GetMapping("/{name}/pods")
    @Operation(summary = "列出节点上的 Pod（按 spec.nodeName，跨命名空间）")
    public ResponseData<List<PodDTO>> pods(@PathVariable String name, @RequestParam String clusterId,
                                            @RequestParam(required = false) String namespace,
                                            @RequestParam(required = false) String podName) {
        accessResolver.assertClusterAccess(clusterId);
        NamespacedOperations<PodDTO> podOps = operationsFactory.getAdminNamespacedOperation(ResourceType.POD, clusterId);
        if (namespace != null || podName != null) {
            if (!StringUtils.hasText(namespace) || !StringUtils.hasText(podName)) {
                throw new IllegalArgumentException("请同时指定命名空间和 Pod 名称");
            }
            PodDTO pod = podOps.get(namespace, podName);
            return new ResponseData<>(pod != null && name.equals(pod.getNodeName()) ? List.of(pod) : List.of());
        }
        return new ResponseData<>(podOps.list(null, null, "spec.nodeName=" + name));
    }

    /**
     * 节点上某 Pod 的 YAML（只读；集群域 admin，边界=集群注册表）。
     *
     * @param name 目标名称
     * @param namespace 资源所属的命名空间
     * @param podName Pod 名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/pods/{namespace}/{podName}/yaml")
    @Operation(summary = "节点上某 Pod 的 YAML（只读；集群域 admin，边界=集群注册表）")
    public ResponseData<String> podYaml(@PathVariable String name, @PathVariable String namespace,
                                        @PathVariable String podName, @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        // 节点视图按已登记集群使用管理端读取 Pod，实际定位条件是命名空间和 Pod 名。
        NamespacedOperations<PodDTO> podOps = operationsFactory.getAdminNamespacedOperation(ResourceType.POD, clusterId);
        return new ResponseData<>(podOps.yaml(namespace, podName));
    }

    /**
     * 节点上某 Pod 的日志（增量轮询 sinceTime；初始化回看 tailLines/sinceSeconds + timestamps；previous=true 取上一次终止的容器实例）。
     *
     * @param name 目标名称
     * @param namespace 资源所属的命名空间
     * @param podName Pod 名称
     * @param clusterId 目标集群标识
     * @param container 容器名称
     * @param sinceSeconds 相对当前时间回溯的秒数
     * @param sinceTime 日志起始时间
     * @param tailLines 读取的尾部日志行数
     * @param previous 是否读取上一容器实例的日志
     */
    @GetMapping(value = "/{name}/pods/{namespace}/{podName}/logs")
    @Operation(summary = "节点上某 Pod 的日志（增量轮询 sinceTime；初始化回看 tailLines/sinceSeconds + timestamps；"
            + "previous=true 取上一次终止的容器实例）")
    public StreamingResponseBody podLogs(@PathVariable String name, @PathVariable String namespace,
                                         @PathVariable String podName, @RequestParam String clusterId,
                                         @RequestParam(required = false) String container,
                                         @RequestParam(required = false) Integer sinceSeconds,
                                         @RequestParam(required = false) String sinceTime,
                                         @RequestParam(required = false) Integer tailLines,
                                         @RequestParam(required = false) Boolean previous) {
        accessResolver.assertClusterAccess(clusterId);
        // 节点日志按集群管理身份读取，容器和 Pod 均由请求指定。
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        // 恒带 timestamps：每行加 RFC3339Nano 前缀，前端据此做增量游标、展示时剥掉前缀还原原始日志。
        // ⚠️ previous=true 时这条链会降级（丢掉 limitBytes）—— 见 PodLogQuery 的类注释。
        TimeTailPrettyLoggable loggable = PodLogQuery.withPrevious(
                PodLogQuery.open(client, namespace, podName, container),
                Boolean.TRUE.equals(previous));

        return outputStream -> PodLogQuery.stream(loggable, sinceTime, tailLines, sinceSeconds, outputStream);
    }

    /**
     * 节点事件（involvedObject.kind=Node）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 封装在统一响应中的 NodeEventDTO 列表
     */
    @GetMapping("/{name}/events")
    @Operation(summary = "节点事件（involvedObject.kind=Node）")
    public ResponseData<List<NodeEventDTO>> events(@PathVariable String name, @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        return new ResponseData<>(ops(clusterId).listEvents(name));
    }

    private CoreV1NodeOperations ops(String clusterId) {
        return operationsFactory.getNodeOperation(clusterId);
    }

    /** 标签 + Taint 更新请求体（局部 DTO，不入库）。 */
    @Schema(description = "节点标签与污点更新请求")
    public static class NodeLabelTaintRequest {
        @Schema(description = "节点标签，按字段整体替换。省略或传 null 保持原值，空对象清空标签")
        private Map<String, String> labels;
        @Schema(description = "节点污点，按字段整体替换。省略或传 null 保持原值，空数组清空污点")
        private List<NodeTaintDTO> taints;

        public Map<String, String> getLabels() { return labels; }
        public void setLabels(Map<String, String> labels) { this.labels = labels; }
        public List<NodeTaintDTO> getTaints() { return taints; }
        public void setTaints(List<NodeTaintDTO> taints) { this.taints = taints; }
    }

    /** Drain 请求体。 */
    @Schema(description = "节点驱逐请求")
    public static class NodeDrainRequest {
        @Schema(description = "集群标识")
        private String clusterId;
        @Schema(description = "待驱逐的节点名称")
        private String name;
        @Schema(description = "是否强制驱逐")
        private Boolean force;
        @Schema(description = "是否允许删除使用 emptyDir 的 Pod")
        private Boolean deleteEmptyDir;

        public String getClusterId() { return clusterId; }
        public void setClusterId(String clusterId) { this.clusterId = clusterId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public Boolean getForce() { return force; }
        public void setForce(Boolean force) { this.force = force; }
        public Boolean getDeleteEmptyDir() { return deleteEmptyDir; }
        public void setDeleteEmptyDir(Boolean deleteEmptyDir) { this.deleteEmptyDir = deleteEmptyDir; }
    }
}
