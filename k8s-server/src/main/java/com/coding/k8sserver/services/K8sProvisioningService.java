package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.constants.SystemConstant;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.ClusterRoleDTO;
import com.coding.common.models.k8s.dto.ImagePullSecretRefDTO;
import com.coding.common.models.k8s.dto.PolicyRuleDTO;
import com.coding.common.models.k8s.dto.RulesPayload;
import com.coding.common.models.k8s.dto.ServiceAccountDTO;
import com.coding.common.models.k8s.dto.admin.AdminCleanupRequest;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.utils.K8sNaming;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8score.operations.NamespacedOperations;
import io.fabric8.kubernetes.api.model.APIGroup;
import io.fabric8.kubernetes.api.model.GroupVersionForDiscovery;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PersistentVolume;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.V1BatchAPIGroupDSL;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * K8s 侧开通/清理（全部走 admin client，幂等）。
 * k8s-server 是唯一接触 K8s 的组件，platform-api 通过 HTTP 端点（/cluster/**、/tenant/**、/namespace/**）调用本服务；
 * 租户/模板/kubeconfig 数据一律自查库（kubeconfig 解密收敛在 KubernetesClientFactory）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class K8sProvisioningService {


    private final KubernetesClientFactory clientFactory;
    private final KubernetesOperationsFactory operationsFactory;
    private final PlatformTenantMapper tenantMapper;
    private final PlatformRbacTemplateMapper templateMapper;
    private final JsonMapper jsonMapper;

    /**
     * 连通性探测（纳管前一次性，明文 kubeconfig；临时 client，测完即关）
     *
     * @return K8s 版本（gitVersion）
     */
    public String probeKubeconfig(String kubeconfig) {
        KubernetesClient probe = null;
        try {
            Config config = Config.fromKubeconfig(kubeconfig);
            probe = new KubernetesClientBuilder().withConfig(config).build();
            return probe.getKubernetesVersion().getGitVersion();
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.K8S_CONNECT_FAILED,
                    "集群连接失败，请检查集群连通性及 kubeconfig 配置", e);
        } finally {
            if (probe != null) {
                probe.close();
            }
        }
    }

    /**
     * 刷新集群 API 能力（运行时 discovery 快照）：先 evict admin client（保证用最新 kubeconfig 重建连接），
     * 再 getApiGroups() 探测 → {group: [version, ...]}。仅探测并返回，持久化在 platform-api 侧。
     */
    public Map<String, List<String>> refreshCapability(String clusterId) {
        clientFactory.evictAdminClient(clusterId);
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        Map<String, List<String>> capability = new LinkedHashMap<>();
        for (APIGroup group : client.getApiGroups().getGroups()) {
            List<GroupVersionForDiscovery> versions = group.getVersions();
            capability.put(group.getName(),
                    versions == null ? List.of() : versions.stream().map(GroupVersionForDiscovery::getVersion).toList());
        }
        return capability;
    }

    /**
     * 失效某集群的 admin client + 派生的全部 tenant client（kubeconfig 变更 / 禁用 / 删除后由 platform-api 调用）。
     * 清缓存不重建：下次 getAdminClient/getTenantClient 会用最新 DB 状态惰性重建。
     */
    public void evictClient(String clusterId) {
        clientFactory.evictAdminClient(clusterId);
    }

    /**
     * 集群纳管 / 数据面重建后的完整开通（幂等）：
     * platform-system + 全部启用租户 SA + 全部模板 ClusterRole
     */
    public void provisionCluster(String clusterId) {
        //创建集群管理所需的命名空间
        ensureNamespace(clusterId, SystemConstant.SYSTEM_NAMESPACE);
        for (PlatformTenant tenant : tenantMapper.listAll()) {
            if (tenant.getStatus() != null && tenant.getStatus() == 1) {
                //创建平台已有的sa
                ensureTenantSa(clusterId, tenant.getServiceAccount());
            }
        }
        for (PlatformRbacTemplate template : templateMapper.listAll()) {
            //创建平台有的clusterrole
            syncTemplateClusterRole(clusterId, template.getName(), parseRules(template.getRules()));
        }
        log.info("集群 {} K8s 侧开通完成", clusterId);
    }

    /**
     * 确保命名空间存在（不存在则创建并打 managed-by 标签）
     */
    public void ensureNamespace(String clusterId, String namespace) {
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        Namespace ns = client.namespaces().withName(namespace).get();
        if (ns == null) {
            client.namespaces().resource(new NamespaceBuilder()
                    .withNewMetadata()
                        .withName(namespace)
                        .withLabels(Map.of(KubernetesClientFactory.MANAGED_BY_LABEL, KubernetesClientFactory.MANAGED_BY_VALUE))
                    .endMetadata()
                    .build()).create();
            log.info("集群 {} 创建命名空间 {}", clusterId, namespace);
        }
    }

    /**
     * 按申请内容准备命名空间。
     *
     * @param clusterId 目标集群标识
     * @param namespace 本次申请或分配的命名空间名称
     * @param requestId 申请或分配记录的标识，用于核对已有命名空间的归属
     * @param expectedUid 此前确认的命名空间 UID。传入时必须与现有空间一致，只有传 {@code null} 才允许在空间不存在时创建
     * @return 新建或经归属校验确认的命名空间 UID
     */
    public String ensureRequestedNamespace(String clusterId, String namespace, String requestId, String expectedUid) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("申请标识不能为空");
        }
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces =
                clientFactory.getAdminClient(clusterId).namespaces();
        String ownerKey = "platform.coding/namespace-request";
        Namespace existing = namespaces.withName(namespace).get();
        if (existing == null) {
            if (expectedUid != null) {
                throw new IllegalStateException("原命名空间已不存在");
            }
            // Kubernetes 原子创建。并发同名创建返回冲突，不能进入后续授权。
            Namespace created = namespaces.resource(new NamespaceBuilder().withNewMetadata().withName(namespace)
                    .addToLabels(KubernetesClientFactory.MANAGED_BY_LABEL, KubernetesClientFactory.MANAGED_BY_VALUE)
                    .addToAnnotations(ownerKey, requestId).endMetadata().build()).create();
            return created.getMetadata().getUid();
        }
        ObjectMeta meta = existing.getMetadata();
        if (meta.getDeletionTimestamp() != null || meta.getUid() == null
                || (expectedUid != null && !expectedUid.equals(meta.getUid()))
                || meta.getAnnotations() == null || !requestId.equals(meta.getAnnotations().get(ownerKey))) {
            throw new IllegalStateException("命名空间已存在或已被重建，不能通过新开申请分配");
        }
        return meta.getUid();
    }

    /**
     * 读取命名空间当前的 UID。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String namespaceUid(String clusterId, String namespace) {
        Namespace ns = clientFactory.getAdminClient(clusterId).namespaces().withName(namespace).get();
        return ns == null ? null : ns.getMetadata().getUid();
    }

    /**
     * 汇总回收前的命名空间资源与归属信息。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public NamespaceRecoveryPreview recoveryPreview(String clusterId, String namespace) {
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        Namespace live = client.namespaces().withName(namespace).get();
        if (live == null || live.getMetadata().getDeletionTimestamp() != null) {
            throw new IllegalStateException("命名空间不存在或正在删除");
        }
        ObjectMeta meta = live.getMetadata();
        String uid = meta.getUid();
        if (uid == null || uid.isBlank()) {
            throw new IllegalStateException("无法核对空间 UID");
        }
        List<String> ownership = new ArrayList<>();
        if (meta.getAnnotations().containsKey("platform.coding/namespace-request")
                || meta.getLabels().containsKey("platform.ackcp.cloud/allocation-id")) {
            ownership.add("空间带有原申请或原分配标识");
        }
        for (RoleBinding binding : client.rbac().roleBindings().inNamespace(namespace).list().getItems()) {
            if (binding.getMetadata().getName().startsWith("tn-") || binding.getSubjects().stream().anyMatch(s ->
                    "ServiceAccount".equals(s.getKind()) && SystemConstant.SYSTEM_NAMESPACE.equals(s.getNamespace())
                    && s.getName().startsWith("tn-"))) {
                ownership.add("已有租户角色绑定 " + binding.getMetadata().getName());
            }
        }
        List<String> endpoints = new ArrayList<>();
        for (io.fabric8.kubernetes.api.model.Service svc : client.services().inNamespace(namespace).list().getItems()) {
            if (svc.getSpec() == null) {
                continue;
            }
            for (ServicePort port : svc.getSpec().getPorts()) {
                if (port.getNodePort() != null) {
                    endpoints.add(svc.getMetadata().getName() + " · NodePort " + port.getNodePort());
                }
            }
            if ("LoadBalancer".equals(svc.getSpec().getType())) {
                endpoints.add(svc.getMetadata().getName() + " · LoadBalancer");
            }
        }
        for (Ingress ingress : client.network().v1().ingresses().inNamespace(namespace).list().getItems()) {
            endpoints.add("Ingress/" + ingress.getMetadata().getName());
        }
        List<String> volumes = new ArrayList<>();
        for (PersistentVolumeClaim claim : client.persistentVolumeClaims().inNamespace(namespace).list().getItems()) {
            String name = claim.getSpec().getVolumeName();
            PersistentVolume pv = name == null ? null : client.persistentVolumes().withName(name).get();
            volumes.add(claim.getMetadata().getName() + " · " + (pv == null ? "未绑定或策略未知" : pv.getSpec().getPersistentVolumeReclaimPolicy()));
        }
        List<Pod> pods = client.pods().inNamespace(namespace).list().getItems();
        // 停止业务后没有 Pod，仍需展示保留的控制器和零副本工作负载。
        TreeSet<String> workloads = new TreeSet<String>();
        AppsAPIGroupDSL apps = client.apps();
        V1BatchAPIGroupDSL batch = client.batch().v1();
        apps.deployments().inNamespace(namespace).list().getItems().forEach(
                obj -> workloads.add("Deployment/" + obj.getMetadata().getName()));
        apps.statefulSets().inNamespace(namespace).list().getItems().forEach(
                obj -> workloads.add("StatefulSet/" + obj.getMetadata().getName()));
        apps.daemonSets().inNamespace(namespace).list().getItems().forEach(
                obj -> workloads.add("DaemonSet/" + obj.getMetadata().getName()));
        batch.cronjobs().inNamespace(namespace).list().getItems().forEach(
                obj -> workloads.add("CronJob/" + obj.getMetadata().getName()));
        batch.jobs().inNamespace(namespace).list().getItems().forEach(
                obj -> workloads.add("Job/" + obj.getMetadata().getName()));
        pods.stream().flatMap(p -> p.getMetadata().getOwnerReferences().stream())
                .map(owner -> owner.getKind() + "/" + owner.getName()).forEach(workloads::add);
        if (!uid.equals(namespaceUid(clusterId, namespace))) {
            throw new IllegalStateException("命名空间在预览期间已变更，请刷新后重试");
        }
        return new NamespaceRecoveryPreview(
                uid, pods.size(), volumes, List.copyOf(workloads), endpoints, ownership, Map.of());
    }

    /**
     * 确保租户 SA 存在（platform-system 下，名为 tn-<serviceAccount>）
     */
    public void ensureTenantSa(String clusterId, String serviceAccount) {
        NamespacedOperations<ServiceAccountDTO> ops = operationsFactory.getAdminNamespacedOperation(
                ResourceType.SERVICE_ACCOUNT, clusterId);
        String saName = K8sNaming.tenantServiceAccount(serviceAccount);
        if (ops.get(SystemConstant.SYSTEM_NAMESPACE, saName) == null) {
            ServiceAccountDTO sa = new ServiceAccountDTO();
            sa.setClusterId(clusterId);
            sa.setName(saName);
            sa.setNamespace(SystemConstant.SYSTEM_NAMESPACE);
            ops.create(sa);
            log.info("集群 {} 创建租户 SA {}", clusterId, saName);
        }
    }

    /** 平台的 Pod 不指定 serviceAccountName 时用的那个 SA —— 拉取凭据就挂在它身上 */
    private static final String DEFAULT_SERVICE_ACCOUNT = "default";

    /**
     * 确保命名空间里有一个 registry 拉取凭据，并把它挂到 {@code default} ServiceAccount 上。
     *
     * <p>幂等：Secret 用 {@code createOrReplace}（重建 / 重投不会因为"已存在"失败）；
     * SA 的列表是**合并去重**而不是整段覆盖 —— 用户手工挂给 default 的别项必须原样保留，
     * 平台那条追加在末尾（同一 host 冲突时 Pod 自己写的先被 containerd 尝试）。
     *
     * <p>⚠️ 这里只做落盘，**不做任何业务判断**：该用哪些凭据、拼出来长什么样，全部在 platform-api。
     * 本方法收一个已经拼好的 dockerconfigjson。
     *
     * <p>⚠️ 走 admin client：分配命名空间时 RoleBinding 是同一个事务里才建好的，裸建命名空间则根本没有
     * 租户上下文 —— 两种情况下用调用方身份都写不进去（spec 2026-10-31 §6.5）。
     */
    public void ensureRegistryPullSecret(String clusterId, String namespace, String secretName,
                                         String dockerConfigJson) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(secretName)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少命名空间或 Secret 名");
        }

        Secret secret = new SecretBuilder()
                .withNewMetadata()
                    .withName(secretName)
                    .withNamespace(namespace)
                    .withLabels(Map.of(KubernetesClientFactory.MANAGED_BY_LABEL,
                            KubernetesClientFactory.MANAGED_BY_VALUE))
                .endMetadata()
                .withType("kubernetes.io/dockerconfigjson")
                .addToData(".dockerconfigjson", Base64.getEncoder()
                        .encodeToString(dockerConfigJson.getBytes(StandardCharsets.UTF_8)))
                .build();
        clientFactory.getAdminClient(clusterId).secrets()
                .inNamespace(namespace).resource(secret).createOrReplace();

        NamespacedOperations<ServiceAccountDTO> ops =
                operationsFactory.getAdminNamespacedOperation(ResourceType.SERVICE_ACCOUNT, clusterId);
        ServiceAccountDTO current = ops.get(namespace, DEFAULT_SERVICE_ACCOUNT);

        List<ImagePullSecretRefDTO> merged = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        if (current != null && current.getImagePullSecrets() != null) {
            for (ImagePullSecretRefDTO ref : current.getImagePullSecrets()) {
                if (ref.getName() != null && seen.add(ref.getName())) {
                    merged.add(ref);
                }
            }
        }
        if (seen.add(secretName)) {
            ImagePullSecretRefDTO ref = new ImagePullSecretRefDTO();
            ref.setName(secretName);
            merged.add(ref);
        }

        ServiceAccountDTO upd = new ServiceAccountDTO();
        upd.setClusterId(clusterId);
        upd.setNamespace(namespace);
        upd.setName(DEFAULT_SERVICE_ACCOUNT);
        upd.setImagePullSecrets(merged);
        if (current == null) {
            ops.create(upd);
        } else {
            ops.update(upd);
        }
        log.info("集群 {} 命名空间 {} 的拉取凭据 {} 已就绪（default SA 上共 {} 条）",
                clusterId, namespace, secretName, merged.size());
    }

    /**
     * 同步模板对应的 ClusterRole（不存在则创建，存在则整体覆盖为传入规则）。
     * 仅供开通 / 分配流程内部使用；单点 CRUD 走 /clusterroles 通用端点。     */
    private void syncTemplateClusterRole(String clusterId, String templateName, List<PolicyRuleDTO> rules) {
        ClusterOperations<ClusterRoleDTO> ops = operationsFactory.getClusterOperation(
                ResourceType.CLUSTER_ROLE, clusterId);
        String crName = K8sNaming.templateClusterRole(templateName);
        ClusterRoleDTO dto = new ClusterRoleDTO();
        dto.setClusterId(clusterId);
        dto.setName(crName);
        dto.setRules(rules);
        if (ops.get(crName) == null) {
            ops.create(dto);
            log.info("集群 {} 创建模板 ClusterRole {}", clusterId, crName);
        } else {
            ops.update(dto);
        }
    }

    /** 租户删除前已完成空间回收，此处仅处理 SA 和连接缓存。 */
    public void cleanupTenant(AdminCleanupRequest req) {
        Set<String> touchedClusters = new HashSet<>();
        if (req.getSaClusterIds() != null) {
            for (String clusterId : req.getSaClusterIds()) {
                touchedClusters.add(clusterId);
                try {
                    // 逐集群尝试删除租户服务账号，单个集群失败仍继续处理其余集群。
                    deleteTenantSa(clusterId, req.getServiceAccount());
                } catch (Exception e) {
                    log.warn("删除集群 {} 的租户 SA 失败", clusterId, FailureDiagnostics.diagnostic(e));
                }
            }
        }
        // 优先使用请求中的租户 ID，租户已软删除时可能无法再通过服务账号查到记录。
        String tenantId = req.getTenantId();
        if (tenantId == null) {
            PlatformTenant tenant = tenantMapper.selectByServiceAccount(req.getServiceAccount());
            tenantId = tenant != null ? tenant.getId() : null;
        }
        if (tenantId != null) {
            for (String clusterId : touchedClusters) {
                // 只要能确定租户，就清理本次涉及集群的客户端缓存，包括账号删除失败的集群。
                clientFactory.clearCache(clusterId, tenantId);
            }
        }
    }

    private void deleteTenantSa(String clusterId, String serviceAccount) {
        NamespacedOperations<ServiceAccountDTO> ops = operationsFactory.getAdminNamespacedOperation(
                ResourceType.SERVICE_ACCOUNT, clusterId);
        // 通过租户账号命名规则定位系统命名空间中的 ServiceAccount，删除使用管理端权限。
        ops.delete(SystemConstant.SYSTEM_NAMESPACE, K8sNaming.tenantServiceAccount(serviceAccount));
    }

    private List<PolicyRuleDTO> parseRules(String rulesJson) {
        return jsonMapper.readValue(rulesJson, RulesPayload.class).rules();
    }

}
