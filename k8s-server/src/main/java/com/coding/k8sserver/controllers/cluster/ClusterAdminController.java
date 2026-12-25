package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.CrdDTO;
import com.coding.common.models.k8s.dto.ClusterEnvironment;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.ClusterAggregateDTO;
import com.coding.common.models.k8s.dto.admin.AdminClusterKeyRequest;
import com.coding.common.models.k8s.dto.admin.AdminProbeRequest;
import com.coding.common.models.k8s.dto.admin.AdminProbeResult;
import com.coding.common.models.k8s.dto.admin.AdminProvisionRequest;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.K8sProvisioningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 平台管理域 - 集群生命周期（/cluster/**）：platform-api 业务编排的 K8s 侧执行入口。
 * 全部走 admin client；本类声明 AccessBoundary.PLATFORM：BoundaryAuthorizationManager 要求调用方持有 PLATFORM_SCOPE（不透传租户上下文）。
 */
@Tag(name = "平台管理域-集群", description = "集群连通性探测 / 集群开通 / API 能力刷新")
@RestController
@RequestMapping("/cluster")
@RequiredArgsConstructor
public class ClusterAdminController implements AccessBoundaryAware {

    /**平台侧端点：{@code BoundaryAuthorizationManager} 要求调用方持有 PLATFORM_SCOPE，与挂载路径无关。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }


    private final K8sProvisioningService provisioning;
    private final KubernetesOperationsFactory operationsFactory;
    private final ResourceAccessResolver accessResolver;

    /**
     * 集群连通性探测。
     *
     * @param req 集群连通性探测请求（纳管前一次性探测，明文 kubeconfig）
     * @return 集群连通性探测结果
     */
    @PostMapping("/probe")
    @Operation(summary = "集群连通性探测", description = "纳管前一次性探测，明文 kubeconfig，临时 client 测完即关")
    public ResponseData<AdminProbeResult> probe(@RequestBody AdminProbeRequest req) {
        AdminProbeResult result = new AdminProbeResult();
        result.setVersion(provisioning.probeKubeconfig(req.getKubeconfig()));
        return new ResponseData<>(result);
    }

    /**
     * 探测 Kubernetes 版本和容器运行时。
     *
     * @param req 集群标识请求：仅需 clusterId 的只读操作（如列集群命名空间）
     * @return 统一响应，数据类型为 ClusterEnvironment
     */
    @PostMapping("/environment")
    @Operation(summary = "探测 Kubernetes 版本和容器运行时")
    public ResponseData<ClusterEnvironment> environment(@RequestBody AdminClusterKeyRequest req) {
        accessResolver.assertClusterAccess(req.getClusterId());
        return new ResponseData<>(operationsFactory.getClusterAggregationOperation(req.getClusterId()).environment());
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
        accessResolver.assertClusterAccess(query.clusterId());
        return new ResponseData<>(operationsFactory.getCrdOperation(query.clusterId()).list());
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
        accessResolver.assertClusterAccess(query.clusterId());
        return new ResponseData<>(operationsFactory.getCrdOperation(query.clusterId()).instances(query));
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
        accessResolver.assertClusterAccess(query.clusterId());
        return new ResponseData<>(operationsFactory.getCrdOperation(query.clusterId()).yaml(query));
    }

    /**
     * 查询原生准入策略和绑定。
     *
     * @param req 集群标识请求：仅需 clusterId 的只读操作（如列集群命名空间）
     * @return 统一响应，数据类型为 NativeAdmissionDTO
     */
    @PostMapping("/admission-policies")
    @Operation(summary = "查询原生准入策略和绑定")
    public ResponseData<NativeAdmissionDTO> nativeAdmission(@RequestBody AdminClusterKeyRequest req) {
        accessResolver.assertClusterAccess(req.getClusterId());
        return new ResponseData<>(operationsFactory.getNativeAdmissionOperation(req.getClusterId()).list());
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
        accessResolver.assertClusterAdmin(request.clusterId());
        return new ResponseData<>(operationsFactory.getNativeAdmissionOperation(request.clusterId()).preview(request));
    }

    /**
     * 提交原生准入策略或绑定变更。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/admission-policies/change")
    @Operation(summary = "提交原生准入策略或绑定变更")
    public ResponseData<Void> changePolicy(@RequestBody NativeAdmissionDTO.Request request) {
        accessResolver.assertClusterAdmin(request.clusterId());
        operationsFactory.getNativeAdmissionOperation(request.clusterId()).change(request);
        return new ResponseData<>();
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
        accessResolver.assertClusterAccess(request.clusterId());
        return new ResponseData<>(operationsFactory.getAdmissionWebhookOperation(request.clusterId()).preview(request));
    }

    /**
     * 按资源版本维护单条准入 Webhook。
     *
     * @param request 请求参数
     * @return 接口返回的文本及响应状态
     */
    @PostMapping("/admission-webhooks/change")
    @Operation(summary = "按资源版本维护单条准入 Webhook")
    public ResponseData<String> changeWebhook(@RequestBody AdmissionWebhookDTO.Request request) {
        accessResolver.assertClusterAdmin(request.clusterId());
        return new ResponseData<>(operationsFactory.getAdmissionWebhookOperation(request.clusterId()).change(request));
    }

    /**
     * 查看集群准入 Webhook 及其后端状态。
     *
     * @param req 集群标识请求：仅需 clusterId 的只读操作（如列集群命名空间）
     * @return 封装在统一响应中的 AdmissionWebhookDTO 列表
     */
    @PostMapping("/admission-webhooks")
    @Operation(summary = "查看集群准入 Webhook 及其后端状态")
    public ResponseData<List<AdmissionWebhookDTO>> admissionWebhooks(@RequestBody AdminClusterKeyRequest req) {
        accessResolver.assertClusterAccess(req.getClusterId());
        return new ResponseData<>(operationsFactory.getAdmissionWebhookOperation(req.getClusterId()).list());
    }

    /**
     * 集群资源聚合快照。
     *
     * @param req 集群标识请求：仅需 clusterId 的只读操作（如列集群命名空间）
     * @return 统一响应，数据类型为 ClusterAggregateDTO
     */
    @PostMapping("/resource-aggregate")
    @Operation(summary = "集群资源聚合快照",
            description = "跨命名空间一次 pass（固定 9 次 list，与命名空间数量无关）产出：总量 + per-namespace 明细 + "
                    + "异常 Pod + 节点健康 + 存储统计。K8s 语义全在 ClusterAggregationOperations，本端点只做边界校验 + 透传")
    public ResponseData<ClusterAggregateDTO> resourceAggregate(@RequestBody AdminClusterKeyRequest req) {
        accessResolver.assertClusterAccess(req.getClusterId());
        return new ResponseData<>(operationsFactory.getClusterAggregationOperation(req.getClusterId()).aggregate());
    }

    /**
     * 集群开通（幂等）。
     *
     * @param req 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/provision")
    @Operation(summary = "集群开通（幂等）", description = "platform-system + 全部启用租户 SA + 全部模板 ClusterRole")
    public ResponseData<Void> provision(@RequestBody AdminProvisionRequest req) {
        provisioning.provisionCluster(req.getClusterId());
        return new ResponseData<>();
    }

    /**
     * 刷新集群 API 能力。
     *
     * @param req 集群标识请求：仅需 clusterId 的只读操作（如列集群命名空间）
     * @return 统一响应，数据类型为 Map&lt;String, List&lt;String&gt;&gt
     */
    @PostMapping("/capability/refresh")
    @Operation(summary = "刷新集群 API 能力", description = "evict admin client 后 getApiGroups() 探测，返回 group→versions（持久化在 platform-api 侧）")
    public ResponseData<Map<String, List<String>>> refreshCapability(@RequestBody AdminClusterKeyRequest req) {
        return new ResponseData<>(provisioning.refreshCapability(req.getClusterId()));
    }

    /**
     * 失效集群 client 缓存。
     *
     * @param req 集群标识请求：仅需 clusterId 的只读操作（如列集群命名空间）
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/client/evict")
    @Operation(summary = "失效集群 client 缓存", description = "kubeconfig 变更 / 禁用 / 删除后调用，清除 admin + 派生 tenant client（不重建，下次访问惰性重建）")
    public ResponseData<Void> evictClient(@RequestBody AdminClusterKeyRequest req) {
        provisioning.evictClient(req.getClusterId());
        return new ResponseData<>();
    }

}
