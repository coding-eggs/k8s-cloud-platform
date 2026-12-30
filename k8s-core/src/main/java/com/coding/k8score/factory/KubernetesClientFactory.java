package com.coding.k8score.factory;

import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.constants.SystemConstant;
import com.coding.common.utils.AESUtils;
import com.coding.common.utils.K8sNaming;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;
import io.fabric8.kubernetes.api.model.authentication.TokenRequest;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.client.Config;
import java.time.Instant;
import java.util.HashMap;
import java.util.Objects;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 管理集群连接，区分管理端与租户客户端，并在连接信息变化时清理缓存。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KubernetesClientFactory {

    public static final String MANAGED_BY_LABEL = "app.kubernetes.io/managed-by";
    public static final String MANAGED_BY_VALUE = "k8s-cloud-platform";


    @Autowired
    private K8sClusterMapper k8sClusterMapper;

    @Autowired
    private PlatformTenantMapper tenantMapper;

    @Autowired
    private PlatformTenantNamespaceMapper tenantNamespaceMapper;

    @Autowired
    private PlatformRbacTemplateMapper templateMapper;

    @Value("${k8s.cloud.kubeconfig.aes-key:daXs1znnIStfQCVFyC8cvuS9OQZRTgeBJLLrrvu/hUM=}")
    private String AES_KEY;


    private final Map<String, ClusterClients> clientsByCluster = new ConcurrentHashMap<>();

    /** 同一连接版本对应的管理端和租户客户端集合。 */
    private static final class ClusterClients {
        final long revision;
        final KubernetesClient admin;
        final Map<String, KubernetesClient> tenants = new ConcurrentHashMap<>();
        final Map<String, Instant> tokenExpiry = new ConcurrentHashMap<>();
        boolean retired;

        ClusterClients(long revision, KubernetesClient admin) {
            this.revision = revision;
            this.admin = admin;
        }

        synchronized void retire() {
            retired = true;
            tenants.values().forEach(KubernetesClientFactory::closeClient);
            tenants.clear();
            closeClient(admin);
        }
    }


    /**
     * 由 k8s-server 的后台任务调用。逐个探测启用的集群，必要时补全 platform-system，
     * 写回连接状态并淘汰过期连接。工厂初始化不访问远端集群。
     */
    public void probeAllClusters() {
        Map<String, ClusterClients> observed = Map.copyOf(clientsByCluster);
        List<K8sCluster> clusters;
        try {
            clusters = k8sClusterMapper.listAll();
        } catch (Exception e) {
            log.warn("集群探活：取集群清单失败，跳过这一轮，异常类型={}", e.getClass().getSimpleName());
            return;
        }
        // 即使该副本只剩长连接、没有新请求，也在下一轮探活淘汰旧凭据。
        HashMap<String, K8sCluster> live = new HashMap<String, K8sCluster>();
        clusters.forEach(cluster -> live.put(cluster.getClusterId(), cluster));
        observed.forEach((id, cached) -> {
            K8sCluster state = live.get(id);
            if (state == null || state.getConnectionRevision() > cached.revision
                    || (state.getConnectionRevision() == cached.revision && !Integer.valueOf(1).equals(state.getEnabled()))) {
                clientsByCluster.computeIfPresent(id, (key, current) -> {
                    if (current != cached) {
                        return current;
                    }
                    current.retire();
                    return null;
                });
            }
        });
        int available = 0;
        int unavailable = 0;
        for (K8sCluster cluster : clusters) {
            if (Integer.valueOf(1).equals(cluster.getEnabled())) {
                if (probeCluster(cluster)) {
                    available++;
                } else {
                    unavailable++;
                }
            }
        }
        log.info("集群探活完成：{} 个可用，{} 个不可用", available, unavailable);
    }

    /** @return 集群是否可用 */
    private boolean probeCluster(K8sCluster cluster) {
        try (KubernetesClient client = createAdminClient(cluster)) {
            // 临时 client：探完即关，不放进缓存（缓存只由 get*Client 冷启动时填充）
            if (!client.namespaces().withName(SystemConstant.SYSTEM_NAMESPACE).isReady()) {
                client.namespaces().resource(new NamespaceBuilder()
                                .withNewMetadata()
                                .withName(SystemConstant.SYSTEM_NAMESPACE)
                                .withLabels(Map.of(MANAGED_BY_LABEL, MANAGED_BY_VALUE))
                                .endMetadata()
                                .build())
                        .create();
                log.info("集群 {} 补全系统命名空间 {}", cluster.getClusterId(), SystemConstant.SYSTEM_NAMESPACE);
            }
            updateStatus(cluster.getClusterId(), K8sCluster.ClusterStatus.CONNECTED);
            return true;
        } catch (Exception e) {
            log.warn("集群 {} 探活失败，标记 DISCONNECTED，异常类型={}", cluster.getClusterId(), e.getClass().getSimpleName());
            updateStatus(cluster.getClusterId(), K8sCluster.ClusterStatus.DISCONNECTED);
            return false;
        }
    }

    /** 回写集群状态；库写失败只告警，不能反过来影响探活与启动。 */
    private void updateStatus(String clusterId, K8sCluster.ClusterStatus status) {
        try {
            K8sCluster upd = new K8sCluster();
            upd.setClusterId(clusterId);
            upd.setStatus(status);
            k8sClusterMapper.updateByPrimaryKeySelective(upd);
        } catch (Exception e) {
            log.warn("回写集群 {} 状态为 {} 失败，异常类型={}", clusterId, status, e.getClass().getSimpleName());
        }
    }

    /**
     * 获取管理员权限的 client
     * @param clusterId 集群id
     * @return client
     */
    public KubernetesClient getAdminClient(String clusterId) {
        KubernetesClient client = currentClients(clusterId).admin;
        AuditTrail.identity("ADMIN");
        return client;
    }

    /**
     * 单独读取启用中的连接版本，供跨客户端和 Helm 的操作核对目标一致性。
     *
     * @param clusterId 目标集群标识
     * @return 当前登记的连接版本，不加载连接凭据
     * @throws CloudPlatformException 集群不存在或已停用
     */
    public long enabledConnectionRevision(String clusterId) {
        K8sCluster state = k8sClusterMapper.selectConnectionState(clusterId);
        requireEnabled(state);
        return state.getConnectionRevision();
    }

    /**
     * 从登记信息核实集群画像，不接受执行请求自行声明的角色。
     *
     * @param clusterId 目标集群标识
     * @return 当前启用的集群是否明确登记为业务集群
     * @throws CloudPlatformException 集群不存在或已停用
     */
    public boolean isBusinessCluster(String clusterId) {
        K8sCluster state = k8sClusterMapper.selectConnectionState(clusterId);
        requireEnabled(state);
        return "BUSINESS".equals(state.getClusterRole());
    }

    /** 核对集群当前连接版本并取得对应客户端集合。 */
    private ClusterClients currentClients(String clusterId) {
        // 复用客户端之前先查启用状态和连接版本，版本相同才直接命中缓存。
        K8sCluster state = k8sClusterMapper.selectConnectionState(clusterId);
        if (state == null || !Integer.valueOf(1).equals(state.getEnabled())) {
            // 使本次观察到的旧连接失效，已更新到更高版本的客户端仍可保留。
            retireAtMost(clusterId, state == null ? Long.MAX_VALUE : state.getConnectionRevision());
            requireEnabled(state);
        }
        ClusterClients cached = clientsByCluster.get(clusterId);
        if (cached != null && cached.revision == state.getConnectionRevision()) {
            return cached;
        }
        // 以集群为单位串行更新缓存，进入更新逻辑后重新读库确认当前版本。
        return clientsByCluster.compute(clusterId, (id, existing) -> {
            K8sCluster cluster = k8sClusterMapper.selectByPrimaryKey(id);
            requireEnabled(cluster);
            if (existing != null) {
                if (existing.revision == cluster.getConnectionRevision()) {
                    return existing;
                }
                // 处于旧数据库事务快照中的请求不能把已经轮换的连接换回去。
                if (existing.revision > cluster.getConnectionRevision()) {
                    throw new CloudPlatformException(EnumResponseType.ERROR, "集群连接配置已变更，请重新发起操作");
                }
            }
            // 先建立新管理端连接，再让旧版本的客户端集合退出使用。
            KubernetesClient client = createAdminClient(cluster);
            if (existing != null) {
                existing.retire();
            }
            return new ClusterClients(cluster.getConnectionRevision(), client);
        });
    }

    /**
     * 解密后的 admin kubeconfig（S3.6：helm 需要文件而不是 fabric8 client）。
     * <p>⚠️ 调用方必须立即使用并丢弃，不得写日志、不得落盘到临时目录之外。
     */
    public String adminKubeconfig(String clusterId) {
        // Helm 直接使用配置内容，因此每次都从集群记录取当前 kubeconfig。
        K8sCluster k8sCluster = k8sClusterMapper.selectByPrimaryKey(clusterId);
        // 集群不存在或已停用时立即拒绝，不能继续解密连接凭据。
        requireEnabled(k8sCluster);
        // 从最新集群记录解密 kubeconfig，供 Helm 直接读取配置文本。
        return AESUtils.decrypt(k8sCluster.getKubeconfig(), AES_KEY);
    }

    /**
     * 获取租户的client
     * @param clusterId 集群id
     * @param tenantId 租户id
     * @return client
     */
    public KubernetesClient getTenantClient(String clusterId, String tenantId) {
        // 管理端连接和租户连接共用集群版本，配置轮换后不能复用旧版本的租户客户端。
        ClusterClients clients = currentClients(clusterId);
        // 即使客户端缓存命中，也要重新确认租户可用且已分配服务账号。
        PlatformTenant tenant = tenantMapper.selectByPrimaryKey(tenantId);
        if (tenant == null || tenant.getStatus() == null || tenant.getStatus() != 1 || !StringUtils.hasText(tenant.getServiceAccount())) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE);
        }
        synchronized (clients) {
            if (clients.retired) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "集群连接配置已变更，请重新发起操作");
            }
            KubernetesClient cached = clients.tenants.get(tenantId);
            // 只复用有效期还剩 30 秒以上的租户连接，临近过期的令牌走后续刷新流程。
            if (cached != null && Instant.now().plusSeconds(30).isBefore(clients.tokenExpiry.getOrDefault(tenantId, Instant.MIN))) {
                // 命中缓存时也要为本次请求记录租户服务账号身份。
                AuditTrail.identity("SA:" + K8sNaming.tenantServiceAccount(tenant.getServiceAccount()));
                return cached;
            }
            // 使用当前管理端连接申请新令牌，客户端创建成功后才替换原缓存。
            KubernetesClient fresh = createTenantClient(clients.admin, clusterId, tenant, clients.tokenExpiry);
            clients.tenants.put(tenantId, fresh);
            if (cached != null) {
                closeClient(cached);
            }
            // 刷新期间使用过管理端凭据，返回前将本次审计身份设为租户服务账号。
            AuditTrail.identity("SA:" + K8sNaming.tenantServiceAccount(tenant.getServiceAccount()));
            return fresh;
        }
    }

    /** 用租户服务账号的身份建立集群连接。 */
    KubernetesClient createTenantClient(KubernetesClient adminClient, String clusterId, PlatformTenant tenant,
                                                 Map<String, Instant> expirations) {
        String tenantId = tenant.getId();
        // 通过管理端检查系统命名空间中的租户服务账号，未就绪时尝试创建。
        if(!adminClient.serviceAccounts()
                .inNamespace(SystemConstant.SYSTEM_NAMESPACE)
                .withName(K8sNaming.tenantServiceAccount(tenant.getServiceAccount()))
                .isReady()) {
            adminClient.serviceAccounts().resource(new ServiceAccountBuilder()
                            .withNewMetadata()
                            .withName(K8sNaming.tenantServiceAccount(tenant.getServiceAccount()))
                            .withNamespace(SystemConstant.SYSTEM_NAMESPACE)
                            .endMetadata()
                            .build())
                    .create();
        }

        // 逐个检查当前集群的命名空间分配，仅为仍有效的分配补建缺失的绑定。
        ensureRoleBindings(adminClient, clusterId, tenant);

        // 向租户服务账号申请短期令牌，返回的过期时间用于判断下次能否复用连接。
        TokenRequest tokenRequest = adminClient.serviceAccounts()
                .inNamespace(SystemConstant.SYSTEM_NAMESPACE)
                .withName(K8sNaming.tenantServiceAccount(tenant.getServiceAccount()))
                .tokenRequest();

        if (tokenRequest == null || tokenRequest.getStatus() == null || !StringUtils.hasText(tokenRequest.getStatus().getToken())) {
            throw new CloudPlatformException(EnumResponseType.SERVICE_ACCOUNT_NOT_EXIST);
        }
        String token = tokenRequest.getStatus().getToken();
        Instant expiry = Instant.parse(tokenRequest.getStatus().getExpirationTimestamp());
        // 从管理端配置提取连接参数，新客户端只使用本次申请的租户令牌认证。
        Config config = tenantConfig(adminClient.getConfiguration(), token);
        KubernetesClient client = new KubernetesClientBuilder().withConfig(config).build();
        expirations.put(tenantId, expiry);
        return client;
    }

    // 只复制集群地址、信任设置和传输参数，避免把管理端令牌或客户端私钥带入租户连接。
    static Config tenantConfig(Config source, String token) {
        Config config = Config.empty();
        config.setMasterUrl(source.getMasterUrl());
        config.setCaCertData(source.getCaCertData());
        config.setCaCertFile(source.getCaCertFile());
        config.setTrustCerts(source.isTrustCerts());
        config.setDisableHostnameVerification(source.isDisableHostnameVerification());
        config.setHttp2Disable(source.isHttp2Disable());
        config.setOauthToken(token);
        return config;
    }

    static boolean sameActiveAllocation(PlatformTenantNamespace expected, PlatformTenantNamespace active, String uid) {
        return active != null && StringUtils.hasText(expected.getId()) && StringUtils.hasText(expected.getRoleTemplateId())
                && Objects.equals(expected.getTenantId(), active.getTenantId())
                && Objects.equals(expected.getClusterId(), active.getClusterId())
                && Objects.equals(expected.getNamespace(), active.getNamespace())
                && StringUtils.hasText(uid) && uid.equals(expected.getNamespaceUid())
                && uid.equals(active.getNamespaceUid()) && Objects.equals(expected.getId(), active.getId())
                && Objects.equals(expected.getRoleTemplateId(), active.getRoleTemplateId())
                && "ACTIVE".equals(active.getLifecycle());
    }

    static boolean matchesBinding(RoleBinding binding, String sa, String role) {
        return binding.getRoleRef() != null && "ClusterRole".equals(binding.getRoleRef().getKind())
                && role.equals(binding.getRoleRef().getName()) && binding.getSubjects() != null
                && binding.getSubjects().size() == 1 && binding.getSubjects().stream().allMatch(subject ->
                "ServiceAccount".equals(subject.getKind()) && sa.equals(subject.getName())
                        && SystemConstant.SYSTEM_NAMESPACE.equals(subject.getNamespace()));
    }

    /**
     * 检查并补齐集群访问所需的角色绑定。
     *
     * @param adminClient 访问目标集群的客户端
     * @param clusterId 目标集群标识
     */
    void ensureRoleBindings(KubernetesClient adminClient, String clusterId, PlatformTenant tenant) {
        // 先按租户列出分配，再限定到本次创建客户端的集群。
        List<PlatformTenantNamespace> allocations = tenantNamespaceMapper.listByTenant(tenant.getId()).stream()
                .filter(a -> clusterId.equals(a.getClusterId()))
                .toList();
        if (allocations.isEmpty()) {
            return;
        }
        // 各目标空间的 RoleBinding 与系统命名空间中的租户服务账号同名。
        String rbName = K8sNaming.tenantServiceAccount(tenant.getServiceAccount());
        for (PlatformTenantNamespace allocation : allocations) {
            String namespace = allocation.getNamespace();
            try {
                // 初始列表只提供候选空间，按租户、集群和空间重新确认分配状态及身份。
                PlatformTenantNamespace active =
                        tenantNamespaceMapper.selectByTenantClusterNs(tenant.getId(), clusterId, namespace);
                if (!sameActiveAllocation(allocation, active, allocation.getNamespaceUid())) {
                    log.debug("空间分配已失效或身份信息不完整，跳过授权补建 cluster={} namespace={}", clusterId, namespace);
                    continue;
                }
                Namespace ns = adminClient.namespaces().withName(namespace).get();
                // 补建授权前重新比对当前分配和集群中的 UID，同名重建的命名空间不能沿用原授权。
                if (ns == null || ns.getMetadata().getDeletionTimestamp() != null
                        || !sameActiveAllocation(allocation, active, ns.getMetadata().getUid())) {
                    log.warn("空间已变更，跳过授权补建 cluster={} namespace={}", clusterId, namespace);
                    continue;
                }
                // 使用当前分配指定的角色模板确定预期的 ClusterRole，模板不可用时跳过。
                PlatformRbacTemplate template = templateMapper.selectByPrimaryKey(active.getRoleTemplateId());
                if (template == null || !StringUtils.hasText(template.getName())) {
                    log.warn("角色模板不可用，跳过授权补建 cluster={} namespace={}", clusterId, namespace);
                    continue;
                }
                RoleBinding existing = adminClient.rbac().roleBindings().inNamespace(namespace).withName(rbName).get();
                if (existing != null) {
                    // 核对同名绑定的角色及唯一主体，发现不匹配时仅告警，保留现有绑定。
                    if (!matchesBinding(existing, rbName, K8sNaming.templateClusterRole(template.getName()))) {
                        log.warn("同名 RoleBinding 主体或角色不符，保留原绑定 cluster={} namespace={}", clusterId, namespace);
                    }
                    continue;
                }
                // 创建前再次查询分配，核对分配 ID、角色模板及先前读到的空间 UID，任一变化都跳过。
                if (!sameActiveAllocation(allocation, tenantNamespaceMapper.selectByTenantClusterNs(
                        tenant.getId(), clusterId, namespace), ns.getMetadata().getUid())) {
                    continue;
                }
                RoleBinding roleBinding = new RoleBindingBuilder()
                        .withNewMetadata()
                            .withName(rbName)
                            .withNamespace(namespace)
                        .endMetadata()
                        .withNewRoleRef()
                            .withApiGroup("rbac.authorization.k8s.io")
                            .withKind("ClusterRole")
                            .withName(K8sNaming.templateClusterRole(template.getName()))
                        .endRoleRef()
                        .addNewSubject()
                            .withApiGroup("")
                            .withKind("ServiceAccount")
                            .withName(rbName)
                            .withNamespace(SystemConstant.SYSTEM_NAMESPACE)
                        .endSubject()
                        .build();
                // 只尝试新建缺失的绑定，失败时记录当前空间并继续检查其余分配。
                adminClient.rbac().roleBindings().resource(roleBinding).create();
                log.info("集群 {} 命名空间 {} 补建租户 RoleBinding {}", clusterId, namespace, rbName);
            } catch (Exception e) {
                log.warn("集群 {} 命名空间 {} 补建租户 RoleBinding {} 失败",
                        clusterId, namespace, rbName, FailureDiagnostics.diagnostic(e));
            }
        }
    }


    /**
     * 从启用集群的连接配置构建管理端客户端，交由调用方管理缓存与关闭。
     *
     * @param k8sCluster 当前集群记录
     * @return 使用该记录中的 kubeconfig 创建的客户端
     * @throws CloudPlatformException 集群不存在、未启用或缺少 kubeconfig
     */
    KubernetesClient createAdminClient(K8sCluster k8sCluster) {
        requireEnabled(k8sCluster);
        if (!StringUtils.hasText(k8sCluster.getKubeconfig())) {
            throw new CloudPlatformException(EnumResponseType.NON_KUBE_CONFIG);
        }
        String kubeconfig = AESUtils.decrypt(k8sCluster.getKubeconfig(), AES_KEY);
        Config config = Config.fromKubeconfig(kubeconfig);
        return new KubernetesClientBuilder().withConfig(config).build();
    }

    private static void requireEnabled(K8sCluster cluster) {
        if (cluster == null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
        if (!Integer.valueOf(1).equals(cluster.getEnabled())) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_DISABLED);
        }
    }



    /**
     * =========================
     * 清理单个缓存
     * =========================
     */
    public void clearCache(String clusterId, String tenantId) {
        ClusterClients clients = clientsByCluster.get(clusterId);
        if (clients != null) {
            synchronized (clients) {
                clients.tokenExpiry.remove(tenantId);
                KubernetesClient client = clients.tenants.remove(tenantId);
                if (client != null) {
                    closeClient(client);
                }
            }
        }
    }


    /**
     * 失效某集群的 admin client，以及由它派生的全部 tenant client。
     * kubeconfig 变更后旧连接作废：admin + 该集群所有租户 client 都指向旧连接，须一并清除，
     * 下次 getAdminClient/getTenantClient 会用新 kubeconfig 重建。
     */
    public void evictAdminClient(String clusterId) {
        retireAtMost(clusterId, Long.MAX_VALUE);
    }

    private void retireAtMost(String clusterId, long revision) {
        clientsByCluster.computeIfPresent(clusterId, (id, cached) -> {
            if (cached.revision > revision) {
                return cached;
            }
            cached.retire();
            return null;
        });
    }

    private static void closeClient(KubernetesClient client) {
        try {
            client.close();
        } catch (RuntimeException e) {
            log.warn("关闭 Kubernetes 连接失败", FailureDiagnostics.diagnostic(e));
        }
    }

    /**
     * 清理所有缓存（应用关闭或重启时使用）
     */
    @PreDestroy
    public void clearAllCache() {
        clientsByCluster.keySet().forEach(this::evictAdminClient);
    }

    /**
     * cache key
     * @param clusterId 集群id
     * @param tenantId 租户id
     */
    public record ClientKey(String clusterId, String tenantId) {}


}
