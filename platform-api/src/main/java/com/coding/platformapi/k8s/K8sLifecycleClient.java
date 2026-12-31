package com.coding.platformapi.k8s;

import com.coding.common.models.k8s.dto.CrdDTO;
import com.coding.common.models.k8s.dto.ClusterEnvironment;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.ClusterAggregateDTO;
import com.coding.common.models.k8s.dto.admin.AdminCleanupRequest;
import com.coding.common.models.k8s.dto.admin.AdminClusterKeyRequest;
import com.coding.common.models.k8s.dto.admin.AdminNamespaceKeyRequest;
import com.coding.common.models.k8s.dto.admin.AdminProbeRequest;
import com.coding.common.models.k8s.dto.admin.AdminProbeResult;
import com.coding.common.models.k8s.dto.admin.AdminProvisionRequest;
import com.coding.common.models.k8s.dto.admin.AdminRegistryPullEnsureRequest;
import com.coding.common.models.k8s.dto.admin.AdminSaEnsureRequest;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * k8s-server 生命周期 client（{@code /cluster/**}、{@code /tenant/**}、{@code /namespace/create}）：
 * 集群纳管/开通、租户 SA 补建、K8s 侧批量清理与 client 缓存失效，一个方法一个端点，纯传输零业务。
 * <p>
 * 与 {@link K8sClient} 的分工：这些是"动作"，不是标准六端点形态的资源 CRUD，故不复用 DTO 六操作。
 * 同族的专用端点 client 还有 {@link K8sCalicoClient}（Calico 全族）、{@link K8sNodeClient}（节点专属动作）、
 * {@link K8sPodClient}（Pod 流式日志）。
 */
@Component
@RequiredArgsConstructor
public class K8sLifecycleClient {

    private final K8sServerGateway gateway;

    /**
     * 通过执行面获取集群环境信息。
     *
     * @param clusterId 目标集群标识
     */
    public ClusterEnvironment environment(String clusterId) {
        AdminClusterKeyRequest req = new AdminClusterKeyRequest();
        req.setClusterId(clusterId);
        return gateway.exchange(HttpMethod.POST, "/cluster/environment", null, req,
                gateway.responseType(ClusterEnvironment.class));
    }

    /** 通过执行面列出自定义资源定义。 */
    public List<CrdDTO> crds(CrdDTO.Query query) {
        return gateway.exchange(HttpMethod.POST, "/cluster/crds", null, query,
                gateway.listResponseType(CrdDTO.class));
    }

    /** 通过执行面查询自定义资源实例。 */
    public CrdDTO.Page crdInstances(CrdDTO.Query query) {
        return gateway.exchange(HttpMethod.POST, "/cluster/crds/instances", null, query,
                gateway.responseType(CrdDTO.Page.class));
    }

    /** 通过执行面导出自定义资源清单。 */
    public String crdYaml(CrdDTO.Query query) {
        return gateway.exchange(HttpMethod.POST, "/cluster/crds/yaml", null, query,
                gateway.responseType(String.class));
    }

    /**
     * 通过执行面读取原生准入配置。
     *
     * @param clusterId 目标集群标识
     */
    public NativeAdmissionDTO nativeAdmission(String clusterId) {
        AdminClusterKeyRequest req = new AdminClusterKeyRequest();
        req.setClusterId(clusterId);
        return gateway.exchange(HttpMethod.POST, "/cluster/admission-policies", null, req,
                gateway.responseType(NativeAdmissionDTO.class));
    }

    /** 通过执行面预览策略调整。 */
    public NativeAdmissionDTO.Preview previewPolicy(NativeAdmissionDTO.Request request) {
        return gateway.exchange(HttpMethod.POST, "/cluster/admission-policies/preview", null, request,
                gateway.responseType(NativeAdmissionDTO.Preview.class));
    }

    /** 通过执行面提交策略调整。 */
    public void changePolicy(NativeAdmissionDTO.Request request) {
        gateway.exchange(HttpMethod.POST, "/cluster/admission-policies/change", null, request,
                gateway.responseType(Void.class));
    }

    /** 通过执行面预览 Webhook 变更。 */
    public AdmissionWebhookDTO.Preview webhookPreview(AdmissionWebhookDTO.Request request) {
        return gateway.exchange(HttpMethod.POST, "/cluster/admission-webhooks/preview", null, request,
                gateway.responseType(AdmissionWebhookDTO.Preview.class));
    }

    /** 通过执行面提交 Webhook 变更。 */
    public String changeWebhook(AdmissionWebhookDTO.Request request) {
        return gateway.exchange(HttpMethod.POST, "/cluster/admission-webhooks/change", null, request,
                gateway.responseType(String.class));
    }

    /**
     * 通过执行面查询准入 Webhook。
     *
     * @param clusterId 目标集群标识
     */
    public List<AdmissionWebhookDTO> admissionWebhooks(String clusterId) {
        AdminClusterKeyRequest req = new AdminClusterKeyRequest();
        req.setClusterId(clusterId);
        return gateway.exchange(HttpMethod.POST, "/cluster/admission-webhooks", null, req,
                gateway.listResponseType(AdmissionWebhookDTO.class));
    }

    /**连通性探测（纳管前一次性，明文 kubeconfig）→ K8s 版本（gitVersion） */
    public String probe(String kubeconfig) {
        AdminProbeRequest req = new AdminProbeRequest();
        req.setKubeconfig(kubeconfig);
        AdminProbeResult result = gateway.exchange(HttpMethod.POST, "/cluster/probe", null, req,
                gateway.responseType(AdminProbeResult.class));
        return result != null ? result.getVersion() : null;
    }

    /**集群开通（幂等）：platform-system + 全部启用租户 SA + 全部模板 ClusterRole */
    public void provisionCluster(String clusterId) {
        AdminProvisionRequest req = new AdminProvisionRequest();
        req.setClusterId(clusterId);
        gateway.exchange(HttpMethod.POST, "/cluster/provision", null, req, gateway.responseType(Void.class));
    }

    /**
     * 一次调用返回集群总量、各命名空间明细、异常 Pod、节点健康和存储统计。
     * 执行面共做 10 次列表查询，包含空命名空间。{@code ClusterService} 短期缓存结果。
     */
    public ClusterAggregateDTO resourceAggregate(String clusterId) {
        AdminClusterKeyRequest req = new AdminClusterKeyRequest();
        req.setClusterId(clusterId);
        return gateway.exchange(HttpMethod.POST, "/cluster/resource-aggregate", null, req,
                gateway.responseType(ClusterAggregateDTO.class));
    }

    /**刷新集群 API 能力（运行时 discovery 快照）→ group→versions */
    public Map<String, List<String>> refreshCapability(String clusterId) {
        AdminClusterKeyRequest req = new AdminClusterKeyRequest();
        req.setClusterId(clusterId);
        return gateway.exchange(HttpMethod.POST, "/cluster/capability/refresh", null, req,
                gateway.capabilityResponseType());
    }

    /**失效集群 client 缓存（kubeconfig 变更 / 禁用 / 删除后）：admin + 派生 tenant client */
    public void evictClusterClient(String clusterId) {
        AdminClusterKeyRequest req = new AdminClusterKeyRequest();
        req.setClusterId(clusterId);
        gateway.exchange(HttpMethod.POST, "/cluster/client/evict", null, req, gateway.responseType(Void.class));
    }

    /**补建单租户 SA（幂等）；serviceAccount 为裸名（K8s 对象名 = tn- + 该值） */
    public void ensureTenantSa(String clusterId, String serviceAccount) {
        AdminSaEnsureRequest req = new AdminSaEnsureRequest();
        req.setClusterId(clusterId);
        req.setServiceAccount(serviceAccount);
        gateway.exchange(HttpMethod.POST, "/tenant/sa/ensure", null, req, gateway.responseType(Void.class));
    }

    /**
     * 确保命名空间的 registry 拉取凭据（幂等）。
     *
     * <p>k8s-server 侧写 Secret 并合并进 {@code default} SA 的 imagePullSecrets。
     * {@code dockerConfigJson} 是 platform-api 拼好的明文 —— **不要打日志**。
     */
    public void ensureRegistryPullSecret(String clusterId, String namespace, String secretName,
                                         String dockerConfigJson) {
        AdminRegistryPullEnsureRequest req = new AdminRegistryPullEnsureRequest();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        req.setSecretName(secretName);
        req.setDockerConfigJson(dockerConfigJson);
        gateway.exchange(HttpMethod.POST, "/tenant/registry-pull/ensure", null, req,
                gateway.responseType(Void.class));
    }

    /**创建命名空间（幂等，打 managed-by 标签） */
    public void ensureNamespace(String clusterId, String namespace) {
        AdminNamespaceKeyRequest req = new AdminNamespaceKeyRequest();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        gateway.exchange(HttpMethod.POST, "/namespace/create", null, req, gateway.responseType(Void.class));
    }

    /**
     * 通过执行面核对并准备申请的命名空间。
     *
     * @param clusterId 目标集群标识
     * @param namespace 本次申请或分配的命名空间名称
     * @param requestId 申请或分配记录的标识，用于核对已有命名空间的归属
     * @param expectedUid 此前确认的命名空间 UID。传入时必须与现有空间一致，只有传 {@code null} 才允许在空间不存在时创建
     * @return 新建或经归属校验确认的命名空间 UID
     */
    public String ensureRequestedNamespace(String clusterId, String namespace, String requestId, String expectedUid) {
        /**
         * 传递到执行面的集群和命名空间操作参数。
         *
         * @param clusterId 集群标识
         * @param namespace 命名空间名称
         * @param requestId 请求标识
         * @param expectedUid 预期的命名空间 UID
         */
        record Request(String clusterId, String namespace, String requestId, String expectedUid) {}
        return gateway.exchange(HttpMethod.POST, "/namespace/create-for-request", null,
                new Request(clusterId, namespace, requestId, expectedUid), gateway.responseType(String.class));
    }

    /**
     * 通过执行面检测命名空间名称是否可用。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public boolean namespaceNameAvailable(String clusterId, String namespace) {
        AdminNamespaceKeyRequest req = new AdminNamespaceKeyRequest();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        return Boolean.TRUE.equals(gateway.exchange(HttpMethod.POST, "/namespace-availability", null, req, gateway.responseType(Boolean.class)));
    }

    /**
     * 通过执行面检查 CA 存储。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void checkCaStorage(String clusterId, String namespace) {
        AdminNamespaceKeyRequest req = new AdminNamespaceKeyRequest();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        gateway.exchange(HttpMethod.POST, "/namespace/check-ca-storage", null, req, gateway.responseType(Void.class));
    }

    /**
     * 通过执行面检查 CA 操作涉及的成员关系。
     *
     * @param tenantId 租户标识
     */
    public void checkCaMembership(String tenantId) {
        gateway.exchange(HttpMethod.POST, "/namespace/check-ca-membership", Map.of("tenantId", tenantId),
                null, gateway.responseType(Void.class));
    }

    /** 通过执行面核对命名空间分配标签。 */
    public void ensureAllocationLabel(String id) {
        gateway.exchange(HttpMethod.POST, "/namespace/allocation-label", Map.of("allocationId",id),
                null, gateway.responseType(Void.class));
    }

    /**
     * 通过执行面重试回收操作。
     *
     * @param allocationId 命名空间分配记录标识
     * @param lifecycle 发起重试时分配记录所处的生命周期状态，供执行面核对记录是否已变化
     */
    public void retryRecovery(String allocationId, String lifecycle) {
        gateway.exchange(HttpMethod.POST, "/namespace/recovery-retry", null,
                Map.of("allocationId",allocationId,"lifecycle",lifecycle), gateway.responseType(Void.class));
    }

    /**
     * 通过执行面读取命名空间 UID。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String namespaceUid(String clusterId, String namespace) {
        AdminNamespaceKeyRequest req = new AdminNamespaceKeyRequest();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        return gateway.exchange(HttpMethod.POST, "/namespace/uid", null, req, gateway.responseType(String.class));
    }

    /**
     * 通过执行面预览资源回收影响。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public NamespaceRecoveryPreview recoveryPreview(String clusterId, String namespace) {
        AdminNamespaceKeyRequest req = new AdminNamespaceKeyRequest();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        return gateway.exchange(HttpMethod.POST, "/namespace/recovery-preview", null, req,
                gateway.responseType(NamespaceRecoveryPreview.class));
    }

    /**租户 K8s 侧批量清理（k8s-server 内部 best-effort + 清租户 client 缓存） */
    public void cleanupTenant(AdminCleanupRequest req) {
        gateway.exchange(HttpMethod.POST, "/tenant/cleanup", null, req, gateway.responseType(Void.class));
    }

}
