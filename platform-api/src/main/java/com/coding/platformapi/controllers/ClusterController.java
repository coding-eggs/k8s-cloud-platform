package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.*;
import com.coding.platformapi.models.overview.ScopeSummaryView;
import com.coding.platformapi.services.overview.ScopeSummaryService;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.common.audit.AuditTargetResolver;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.metrics.dto.ClusterMetricsRequest;
import com.coding.platformapi.metrics.dto.MetricSeriesResponse;
import com.coding.platformapi.models.ClusterCreateRequest;
import com.coding.platformapi.models.ClusterKeyRequest;
import com.coding.platformapi.models.ClusterToggleRequest;
import com.coding.platformapi.models.ClusterUpdateRequest;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.models.ComponentOperationQuery;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.ComponentInstallService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 集群管理的管理面接口。 */
@Tag(name = "集群管理", description = "集群新增 / 列表 / 详情 / 更新 / 启停 / 删除 / 重新开通 / 刷新 API 能力 / 概览（总量·健康·存储·明细·指标）")
@RestController
@RequestMapping("/cluster")
public class ClusterController {

    @Autowired
    private ClusterService clusterService;

    @Autowired
    private ScopeSummaryService scopeSummaryService;

    @Autowired
    private MetricsService metricsService;

    @Autowired
    private ClusterComponentService componentService;

    @Autowired
    private ComponentInstallService componentInstallService;

    @Autowired
    private AuthContext auth;

    /**
     * 新增集群。
     *
     * @param request 集群纳管请求
     * @return 统一响应，数据类型为 K8sCluster
     */
    @PostMapping("/create")
    @Operation(summary = "新增集群", description = "校验 kubeconfig 连通性后加密入库，并执行 K8s 侧开通（platform-system、租户 SA、模板 ClusterRole）")
    @Auditable(action = AuditAction.CLUSTER_CREATE, target = "#request.clusterName")
    public ResponseData<K8sCluster> create(@RequestBody ClusterCreateRequest request) {
        return new ResponseData<>(clusterService.create(request));
    }

    /**
     * 集群列表。
     *
     * @return 封装在统一响应中的 K8sCluster 列表
     */
    @PostMapping("/list")
    @Operation(summary = "集群列表", description = "返回全部未删除集群（kubeconfig 不下发）")
    public ResponseData<List<K8sCluster>> list() {
        return new ResponseData<>(clusterService.list());
    }

    /**
     * 集群下拉选项（窄投影）。
     *
     * @return 封装在统一响应中的 ClusterService.ClusterOption 列表
     */
    @PostMapping("/options")
    @Operation(summary = "集群下拉选项（窄投影）",
            description = "只返回 clusterId/clusterName/enabled，供命名空间管理等页面做集群选择框；"
                    + "鉴权 platform:allocation:list（与 /cluster/list 的 platform:cluster:manage 区分粒度）")
    public ResponseData<List<ClusterService.ClusterOption>> options() {
        return new ResponseData<>(clusterService.options());
    }

    /**
     * 集群详情。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 K8sCluster
     */
    @PostMapping("/get")
    @Operation(summary = "集群详情")
    public ResponseData<K8sCluster> get(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.get(request));
    }

    /**
     * 更新集群。
     *
     * @param request 集群更新请求
     * @return 统一响应，数据类型为 K8sCluster
     */
    @PostMapping("/update")
    @Operation(summary = "更新集群")
    @Auditable(action = AuditAction.CLUSTER_UPDATE, target = "#request.clusterId")
    public ResponseData<K8sCluster> update(@RequestBody ClusterUpdateRequest request) {
        return new ResponseData<>(clusterService.update(request));
    }

    /**
     * 启用/禁用集群。
     *
     * @param request 集群启用/禁用请求
     * @return 统一响应，数据类型为 K8sCluster
     */
    @PostMapping("/toggleEnabled")
    @Operation(summary = "启用/禁用集群")
    @Auditable(action = AuditAction.CLUSTER_TOGGLE_ENABLED, target = "#request.clusterId")
    public ResponseData<K8sCluster> toggleEnabled(@RequestBody ClusterToggleRequest request) {
        return new ResponseData<>(clusterService.toggleEnabled(request));
    }

    /**
     * 删除集群。
     *
     * @param request 集群 id 请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/delete")
    @Operation(summary = "删除集群", description = "软删除；K8s 侧对象保留，彻底清理由运维处理")
    @Auditable(action = AuditAction.CLUSTER_DELETE, target = "#request.clusterId")
    public ResponseData<Void> delete(@RequestBody ClusterKeyRequest request) {
        clusterService.delete(request);
        return new ResponseData<>();
    }

    /**
     * 重新开通。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 K8sCluster
     */
    @PostMapping("/provision")
    @Operation(summary = "重新开通", description = "幂等重跑 K8s 侧开通：创建失败重试、集群数据面重建后恢复")
    @Auditable(action = AuditAction.CLUSTER_PROVISION, target = "#request.clusterId")
    public ResponseData<K8sCluster> provision(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.provision(request));
    }

    /**
     * 刷新集群 API 能力。
     *
     * @param request 集群 id 请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/capability/refresh")
    @Operation(summary = "刷新集群 API 能力", description = "运行时 discovery 探测（getApiGroups）并持久化到 k8s_cluster.capability；失败透出错误")
    @Auditable(action = AuditAction.CLUSTER_REFRESH_CAPABILITY, target = "#request.clusterId")
    public ResponseData<Void> refreshCapability(@RequestBody ClusterKeyRequest request) {
        clusterService.refreshCapabilityStrict(request.getClusterId());
        return new ResponseData<>();
    }

    /**
     * 读取集群 API 能力。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 Map&lt;String, List&lt;String&gt;&gt
     */
    @PostMapping("/capability/get")
    @Operation(summary = "读取集群 API 能力", description = "返回 k8s_cluster.capability 持久化的 group→versions 快照；未探测返回空对象")
    public ResponseData<Map<String, List<String>>> getCapability(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.getCapability(request.getClusterId()));
    }

    // ===== 集群组件（S1.2）：一页一 controller —— 组件 tab ↔ 本类 =====

    /**
     * 集群组件清单（全量：状态 / 版本 / 健康 / 命名空间 / 影响的功能）。
     *
     * @param request 集群 id 请求
     * @return 封装在统一响应中的 ComponentStatusDTO 列表
     */
    @PostMapping("/components")
    @Operation(summary = "集群组件清单（全量：状态 / 版本 / 健康 / 命名空间 / 影响的功能）",
            description = "平台侧展示用。租户侧门控走 /cluster/component-flags —— 那个投影不含版本与命名空间。")
    public ResponseData<List<ComponentStatusDTO>> components(@RequestBody ClusterKeyRequest request) {
        List<ComponentStatusDTO> rows = componentService.adminStatus(request.getClusterId());
        ImageRegistryService.PlatformSource source =
                componentInstallService.platformImageSource(request.getClusterId());
        rows.forEach(row -> {
            row.setPlatformImageSource(source.label());
            row.setPlatformImageIssue(source.gate().issue());
            row.setPlatformImageWarning(source.gate().warning());
        });
        return new ResponseData<>(rows);
    }

    /**
     * 组件功能旗标（租户可读的窄投影：功能 code → 能不能用 + 原因）。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 Map&lt;String, ComponentFlagDTO&gt
     */
    @PostMapping("/component-flags")
    @Operation(summary = "组件功能旗标（租户可读的窄投影：功能 code → 能不能用 + 原因）",
            description = "租户侧门控的单一出处：CI / 服务网格 / 网络 / HPA 都读它。"
                    + "权限行与 /cluster/capability/get 同源（两行同一路径：管理员 + tenant:cluster:capability:view）。")
    public ResponseData<Map<String, ComponentFlagDTO>> componentFlags(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(componentService.flags(request.getClusterId()));
    }

    /**
     * 内置 chart 的镜像清单。
     *
     * @param request 集群 id 请求
     * @return 封装在统一响应中的 ImageListItemDTO 列表
     */
    @PostMapping("/components/images")
    @Operation(summary = "内置 chart 的镜像清单", description = "上游地址 + 平台 Harbor 地址，供运维核对同步")
    public ResponseData<List<ImageListItemDTO>> componentImages(
            @RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(componentInstallService.imageList(request.getClusterId()));
    }

    /**
     * 重新探测集群组件，返回已保存的版本和运行时字段。
     *
     * @param request 集群 id 请求
     * @return 封装在统一响应中的 String 列表
     */
    @PostMapping("/components/refresh")
    @Auditable(action = AuditAction.CLUSTER_REFRESH_COMPONENTS, target = "#request.clusterId")
    @Operation(summary = "重新探测集群组件，返回已保存的版本和运行时字段")
    public ResponseData<List<String>> refreshComponents(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(componentService.refresh(request.getClusterId()));
    }

    // ===== 组件生命周期（S3.6 批①）：安装 / 升级 =====

    /**
     * 使用临时 Pod 检查 Longhorn 节点和数据盘。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 LonghornPlan.Report
     */
    @PostMapping("/components/longhorn/preflight")
    @Operation(summary = "使用临时 Pod 检查 Longhorn 节点和数据盘")
    public ResponseData<LonghornPlan.Report> longhornPreflight(@RequestBody LonghornPlan.Query request) {
        requirePlatformAdmin();
        return new ResponseData<>(componentInstallService.longhornPreflight(request));
    }

    /**
     * 安装、升级或卸载集群组件（异步，返回操作 id）。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 Long
     */
    @PostMapping("/components/apply")
    @Auditable(action = AuditAction.COMPONENT_APPLY, target = "#request.componentCode")
    @Operation(summary = "安装、升级或卸载集群组件（异步，返回操作 id）",
            description = "helm 执行；平台只管理自己装的 release。进度用 /cluster/components/operations/get 轮询")
    public ResponseData<Long> applyComponent(@RequestBody ComponentApplyRequest request) {
        if ("longhorn".equals(request.getComponentCode())) {
            requirePlatformAdmin();
        }
        TokenUserInfo me = auth.current();
        String operator = me != null ? me.getUsername() : "unknown";
        return new ResponseData<>(componentInstallService.apply(request, operator));
    }

    /**
     * 查询一条组件操作（轮询进度）。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PlatformComponentOperation
     */
    @PostMapping("/components/operations/get")
    @Operation(summary = "查询一条组件操作（轮询进度）",
            description = "body 给 operationId 按 id 查；否则按 clusterId+componentCode 取最近一次成功的操作")
    public ResponseData<PlatformComponentOperation> componentOperation(
            @RequestBody ComponentOperationQuery request) {
        if (request.getOperationId() != null) {
            return new ResponseData<>(componentInstallService.get(request.getOperationId()));
        }
        return new ResponseData<>(
                componentInstallService.latest(request.getClusterId(), request.getComponentCode()));
    }

    /**
     * 按集群列出各组件最近一次操作（含进行中）。
     *
     * @param request 集群 id 请求
     * @return 封装在统一响应中的 PlatformComponentOperation 列表
     */
    @PostMapping("/components/operations/list")
    @Operation(summary = "按集群列出各组件最近一次操作（含进行中）")
    public ResponseData<List<PlatformComponentOperation>> componentOperations(
            @RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(componentInstallService.latestByCluster(request.getClusterId()));
    }

    /**
     * 中止一条进行中的组件操作（释放平台侧并发锁）。
     *
     * @param id 记录标识
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/components/operations/{id}/abandon")
    @Auditable(action = AuditAction.COMPONENT_ABANDON, target = "#id")
    @Operation(summary = "中止一条进行中的组件操作（释放平台侧并发锁）",
            description = "只把操作记录置为 CANCELED，不 kill helm 进程；"
                    + "worker 已随进程消失、或 helm 早已退出但调用没回来时用它解锁")
    public ResponseData<Void> abandonComponentOperation(@PathVariable Long id) {
        TokenUserInfo me = auth.current();
        componentInstallService.abandon(id, me != null ? me.getUsername() : "unknown");
        return new ResponseData<>();
    }

    // ===== 集群概览（B4）：一页一 controller —— 概览页 ↔ 本类 =====

    /**
     * 集群概览计数卡。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 ScopeSummaryView
     */
    @PostMapping("/summary")
    @Operation(summary = "集群概览计数卡", description = "应用 / 中间件 / CI / 告警计数（无读权限的块为 null）+ 节点与命名空间分类")
    public ResponseData<ScopeSummaryView> summary(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(scopeSummaryService.cluster(request.getClusterId()));
    }

    /**
     * 集群概览快照。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 ClusterOverviewDTO
     */
    @PostMapping("/overview")
    @Operation(summary = "集群概览快照",
            description = "总量 + 节点健康/异常 Pod + 存储 + 能力摘要（含 Pending PVC）。"
                    + "聚合来源不可用时聚合派生段为 null（前端「—」），基本信息与能力摘要不受影响")
    public ResponseData<ClusterOverviewDTO> overview(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.overview(request.getClusterId()));
    }

    /**
     * 列出集群 CRD 和转换 Webhook 状态。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 CrdDTO 列表
     */
    @PostMapping("/crds")
    @Operation(summary = "列出集群 CRD 和转换 Webhook 状态")
    public ResponseData<List<CrdDTO>> crds(@RequestBody CrdDTO.Query query) {
        return new ResponseData<>(clusterService.crds(query));
    }

    /**
     * 分页查看自定义资源实例。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 CrdDTO.Page
     */
    @PostMapping("/crds/instances")
    @Operation(summary = "分页查看自定义资源实例")
    public ResponseData<CrdDTO.Page> crdInstances(@RequestBody CrdDTO.Query query) {
        return new ResponseData<>(clusterService.crdInstances(query));
    }

    /**
     * 查看 CRD 或实例的脱敏 YAML。
     *
     * @param query 查询条件
     * @return 资源的 YAML 文本
     */
    @PostMapping("/crds/yaml")
    @Operation(summary = "查看 CRD 或实例的脱敏 YAML")
    public ResponseData<String> crdYaml(@RequestBody CrdDTO.Query query) {
        return new ResponseData<>(clusterService.crdYaml(query));
    }

    /**
     * 查询原生准入策略和绑定。
     *
     * @param request 集群 id 请求
     * @return 统一响应，数据类型为 NativeAdmissionDTO
     */
    @PostMapping("/admission-policies")
    @Operation(summary = "查询原生准入策略和绑定")
    public ResponseData<NativeAdmissionDTO> nativeAdmission(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.nativeAdmission(request.getClusterId()));
    }

    /**
     * 预检原生准入策略或绑定。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 NativeAdmissionDTO.Preview
     */
    @PostMapping("/admission-policies/preview")
    @Operation(summary = "预检原生准入策略或绑定")
    public ResponseData<NativeAdmissionDTO.Preview> previewPolicy(@RequestBody NativeAdmissionDTO.Request request) {
        requirePlatformAdmin();
        return new ResponseData<>(clusterService.previewPolicy(request));
    }

    /**
     * 提交原生准入策略或绑定变更。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/admission-policies/change")
    @Operation(summary = "提交原生准入策略或绑定变更")
    @Auditable(action = AuditAction.CLUSTER_POLICY_CHANGE, target = "#request.name")
    public ResponseData<Void> changePolicy(@RequestBody NativeAdmissionDTO.Request request) {
        requirePlatformAdmin();
        auditAdmission(request.action() + " " + request.kind() + "/" + request.name(),
                new AuditTargetResolver.Scope(null, request.clusterId(), null));
        clusterService.changePolicy(request);
        return new ResponseData<>();
    }

    private void requirePlatformAdmin() {
        TokenUserInfo user = auth.current();
        if (user == null || user.getPlatformRoles() == null || !user.getPlatformRoles().contains("admin")) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
    }

    /**
     * 查看脱敏 Webhook 配置与可能匹配的命名空间。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 AdmissionWebhookDTO.Preview
     */
    @PostMapping("/admission-webhooks/preview")
    @Operation(summary = "查看脱敏 Webhook 配置与可能匹配的命名空间")
    public ResponseData<AdmissionWebhookDTO.Preview> webhookPreview(@RequestBody AdmissionWebhookDTO.Request request) {
        return new ResponseData<>(clusterService.webhookPreview(request));
    }

    /**
     * 按资源版本维护单条准入 Webhook。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/admission-webhooks/change")
    @Operation(summary = "按资源版本维护单条准入 Webhook")
    @Auditable(action = AuditAction.CLUSTER_WEBHOOK_CHANGE, target = "#request.configuration")
    public ResponseData<Void> changeWebhook(@RequestBody AdmissionWebhookDTO.Request request) {
        requirePlatformAdmin();
        AuditTargetResolver.Scope scope = new AuditTargetResolver.Scope(null, request.clusterId(), null);
        String target = request.type() + "/" + request.configuration() + "/" + request.name();
        auditAdmission(request.action() + " " + target, scope);
        String change = clusterService.changeWebhook(request);
        auditAdmission(change + " " + target, scope);
        return new ResponseData<>();
    }

    private static void auditAdmission(String value, AuditTargetResolver.Scope scope) {
        AuditTargetResolver.setResolvedTarget(value.substring(0, Math.min(253, value.length())), scope);
    }

    /**
     * 集群准入 Webhook 及后端诊断（只读）。
     *
     * @param request 集群 id 请求
     * @return 封装在统一响应中的 AdmissionWebhookDTO 列表
     */
    @PostMapping("/admission-webhooks")
    @Operation(summary = "集群准入 Webhook 及后端诊断（只读）")
    public ResponseData<List<AdmissionWebhookDTO>> admissionWebhooks(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.admissionWebhooks(request.getClusterId()));
    }

    /**
     * 集群资源明细（per-namespace）。
     *
     * @param request 集群 id 请求
     * @return 封装在统一响应中的 NamespaceStatEntry 列表
     */
    @PostMapping("/resource-breakdown")
    @Operation(summary = "集群资源明细（per-namespace）",
            description = "「资源明细」tab 懒加载用；与 /overview 同源同一份集群快照 + 同一批 ns 切片，两边数字一致。"
                    + "每行回带 quotaState（配额三档，判定在后端一处）。不可用返回 null")
    public ResponseData<List<NamespaceStatEntry>> resourceBreakdown(@RequestBody ClusterKeyRequest request) {
        return new ResponseData<>(clusterService.resourceBreakdown(request.getClusterId()));
    }

    // ===== 集群级监控指标（委托 MetricsService；按 cluster_name 过滤，多集群不串）=====

    /**
     * 集群 CPU 用量曲线（核）。
     *
     * @param request 集群级监控指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/cpu")
    @Operation(summary = "集群 CPU 用量曲线（核）", description = "跨全集群容器聚合，无 namespace 过滤")
    public ResponseData<MetricSeriesResponse> cpuMetrics(@RequestBody ClusterMetricsRequest request) {
        return new ResponseData<>(metricsService.clusterCpu(request));
    }

    /**
     * 集群内存用量曲线（字节）。
     *
     * @param request 集群级监控指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/memory")
    @Operation(summary = "集群内存用量曲线（字节）", description = "跨全集群容器聚合，无 namespace 过滤")
    public ResponseData<MetricSeriesResponse> memoryMetrics(@RequestBody ClusterMetricsRequest request) {
        return new ResponseData<>(metricsService.clusterMemory(request));
    }

    /**
     * 各命名空间 CPU 用量（核）。
     *
     * @param request 集群级监控指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/cpu/by-namespace")
    @Operation(summary = "各命名空间 CPU 用量（核）", description = "sum by(namespace)；一条序列 = 一个命名空间，图例 = 命名空间名")
    public ResponseData<MetricSeriesResponse> cpuByNamespaceMetrics(@RequestBody ClusterMetricsRequest request) {
        return new ResponseData<>(metricsService.clusterCpuByNamespace(request));
    }

    /**
     * 各命名空间内存用量（字节）。
     *
     * @param request 集群级监控指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/memory/by-namespace")
    @Operation(summary = "各命名空间内存用量（字节）", description = "sum by(namespace)；一条序列 = 一个命名空间，图例 = 命名空间名")
    public ResponseData<MetricSeriesResponse> memoryByNamespaceMetrics(@RequestBody ClusterMetricsRequest request) {
        return new ResponseData<>(metricsService.clusterMemoryByNamespace(request));
    }

    /**
     * 集群网络 IO 曲线（字节/秒，RX/TX）。
     *
     * @param request 集群级监控指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/network")
    @Operation(summary = "集群网络 IO 曲线（字节/秒，RX/TX）", description = "跨全集群容器聚合（netns 在 pod 级），无 namespace 过滤")
    public ResponseData<MetricSeriesResponse> networkMetrics(@RequestBody ClusterMetricsRequest request) {
        return new ResponseData<>(metricsService.clusterNetwork(request));
    }

    /**
     * 集群磁盘 IO 曲线（字节/秒，读/写）。
     *
     * @param request 集群级监控指标查询请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/disk")
    @Operation(summary = "集群磁盘 IO 曲线（字节/秒，读/写）", description = "跨全集群容器聚合，设备过滤沿用 device=~\"/dev/dm-.*\"")
    public ResponseData<MetricSeriesResponse> diskMetrics(@RequestBody ClusterMetricsRequest request) {
        return new ResponseData<>(metricsService.clusterDisk(request));
    }

}
