package com.coding.k8sserver.services;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.GpuAdmissionMember;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/** GPU 只引用已发布的应用端口。由准入成员行锁串行化跨集群的白名单更新。 */
@Component
class GpuAdmissionPorts {
    static final String NS = "istio-system";
    static final String SERVICE = "external-gateway";
    private final K8sClusterMapper clusters;
    private final PlatformIngressPortMapper ports;
    private final KubernetesClientFactory clients;
    private final GpuQuotaWebhookProperties settings;
    private final TransactionTemplate separate;

    GpuAdmissionPorts(K8sClusterMapper clusters, PlatformIngressPortMapper ports,
                      KubernetesClientFactory clients, GpuQuotaWebhookProperties settings,
                      PlatformTransactionManager manager) {
        this.clusters = clusters;
        this.ports = ports;
        this.clients = clients;
        this.settings = settings;
        this.separate = new TransactionTemplate(manager);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.separate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    record Binding(String management, String cluster, int port, KubernetesClient client,
                   long id, String namespace, String appId, String key, String service) {
        // published() 已按服务身份过滤。客户端可能在重连时被替换，不能比较客户端实例。
        boolean samePort(Binding other) {
            return other != null && id == other.id && port == other.port;
        }
    }

    static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("无效的集群 ID");
    }

    List<GpuAdmissionMember> active() { return ports.activeGpuAdmissions(); }

    Binding find(String cluster) {
        validateId(cluster);
        return active().stream().filter(m -> cluster.equals(m.getTargetId()))
                .findFirst().map(m -> binding(m, cluster)).orElse(null);
    }

    Binding binding(GpuAdmissionMember row, String cluster) {
        return new Binding(row.getManagementId(), cluster, row.getPort(), clients.getAdminClient(row.getManagementId()),
                row.getIngressId(), row.getNamespace(), row.getAppId(), row.getServiceKey(), row.getBackendService());
    }

    Binding preview(String cluster) {
        validateId(cluster);
        String management = clusters.activeManagementId();
        if (management == null || management.isBlank()) throw new IllegalStateException("请先设置并启用管理集群");
        if (ports.countLegacyGpuAdmissions() > 0)
            throw new IllegalStateException("仍有旧版独立 GPU 端口，请先使用旧版停用准入并完成回收");
        var rows = ports.gpuIngressCandidates(management, settings.backendNamespace(), settings.getServiceName());
        if (rows.isEmpty()) throw new IllegalStateException("请先在管理集群 " + settings.backendNamespace()
                + " 的 " + settings.getServiceName() + " 应用服务中选择「网关 HTTPS」并发布");
        if (rows.size() != 1)
            throw new IllegalStateException("匹配到多个 HTTPS 服务，请用 GPU_ADMISSION_SERVICE_NAME 指定完整 Service 名");
        var b = binding(rows.getFirst(), cluster);
        requireSameIngress(b, active());
        verify(b);
        return b;
    }

    /** 端口行可在冷却后被其他应用复用。只跟随原管理集群、命名空间、应用和服务。 */
    Binding published(Binding previous) {
        var matches = ports.gpuIngressCandidates(previous.management(), previous.namespace(), previous.key())
                .stream().filter(m -> sameService(previous, m)).toList();
        if (matches.size() > 1) throw new IllegalStateException("同一服务匹配多个已发布的 HTTPS 端口");
        return matches.isEmpty() ? null : binding(matches.getFirst(), previous.cluster());
    }

    private static boolean sameService(Binding b, GpuAdmissionMember m) {
        return b.management().equals(m.getManagementId()) && b.namespace().equals(m.getNamespace())
                && b.appId().equals(m.getAppId()) && b.key().equals(m.getServiceKey())
                && b.service().equals(m.getBackendService());
    }

    private static void requireSameIngress(Binding b, List<GpuAdmissionMember> members) {
        if (members.stream().anyMatch(m -> !sameService(b, m) || b.id() != m.getIngressId() || b.port() != m.getPort()))
            throw new IllegalStateException("GPU 准入正在等待原应用的 HTTPS 入口同步，请检查应用发布状态后重试");
    }

    // 仅在持有成员行锁时更改快照。入口更新先提交，远端 dry-run 回调才能读到新端口。
    void transition(Binding previous, Binding next, String state) {
        if (ports.moveGpuIngress(previous.id(), next.id(), next.port(), state) == 0)
            throw new IllegalStateException("GPU 准入入口已变化，请重试");
    }

    void beginRepair(Binding b, String owner) {
        if (ports.beginGpuRepair(b.cluster(),b.id(),b.port(),owner) != 1)
            throw new IllegalStateException("GPU 准入入口或同步任务已变化");
    }

    void complete(Binding b) {
        ports.completeGpuMove(b.cluster(), b.id(), b.port());
    }

    boolean missing(Binding b) {
        return active().stream().anyMatch(m -> b.cluster().equals(m.getTargetId()) && "MISSING".equals(m.getSyncState()));
    }

    /** 只允许端口池中声明的 TCP 端口，确认 Service、监听和 nodePort 完全一致。 */
    static TreeSet<Integer> declared(Service service) {
        var result = new TreeSet<Integer>();
        if (service != null && service.getSpec() != null && service.getMetadata().getDeletionTimestamp() == null) {
            for (var port : service.getSpec().getPorts()) {
                Integer p = port.getPort();
                if (p != null && p > 0 && p <= 65535 && p.equals(port.getNodePort())
                        && ("pool-" + p).equals(port.getName()) && "TCP".equals(port.getProtocol())
                        && port.getTargetPort() != null && p.equals(port.getTargetPort().getIntVal())) result.add(p);
            }
        }
        return result;
    }

    static void verify(Binding b) {
        if (!declared(service(b.client())).contains(b.port()))
            throw new IllegalStateException("Istio external-gateway 未声明对应的 TCP NodePort，无法保护 GPU 回调端口");
    }

    private static Service service(KubernetesClient client) {
        return client.services().inNamespace(NS).withName(SERVICE).get();
    }

    /** 取得锁后再次核对归属，防止应用在预检后已将端口释放或切换协议。 */
    private void lock(Binding b) {
        var port = ports.lockGpuIngress(b.id());
        if (port == null || !PlatformIngressPort.ACTIVE.equals(port.getStatus())
                || !PlatformIngressPort.OWNER_APP.equals(port.getOwnerKind()) || !"HTTPS".equals(port.getProtocol())
                || !b.management().equals(port.getClusterId()) || !b.namespace().equals(port.getNamespace())
                || b.port() != port.getPort() || !b.appId().equals(port.getAppId()) || !b.key().equals(port.getServiceKey()))
            throw new IllegalStateException("应用 HTTPS 端口已变化，请检查 k8s-server 发布状态");
    }

    // 在同一成员锁下核对入口、更新网络策略并保存确认结果。事务结束后才允许触发回调探针。
    void withPolicyLock(Binding b, boolean registering, Runnable action) {
        separate.executeWithoutResult(status -> {
            if (registering) {
                var ids = clusters.lockAdmissionClusters(b.management(), b.cluster());
                if (!ids.contains(b.management()) || !ids.contains(b.cluster()))
                    throw new IllegalStateException("集群已停用或角色、控制面调度配置已变化，请刷新后重试");
            }
            ports.lockGpuMembers();
            lock(b);
            var members = active();
            requireSameIngress(b, members);
            if (members.stream().anyMatch(m -> "MISSING".equals(m.getSyncState())))
                throw new IllegalStateException("原应用 HTTPS 入口正在恢复，请等待后台同步后重试");
            action.run();
        });
    }

    void saveSources(Binding b, String target, Set<String> sources, boolean create) {
        GpuAdmissionNetworkPolicy.spec(b.port(), sources);
        String ips = String.join(",", new TreeSet<>(sources));
        int changed = create ? ports.insertGpuMember(target, b.id(), ips) : ports.updateGpuSources(target,b.id(),ips);
        if (changed != 1) throw new IllegalStateException("GPU 准入成员已变化，请重新核验");
    }

    void markPolicy(Binding b, boolean valid) {
        ports.markGpuPolicy(b.id(),valid);
    }

    void revoke(Binding b) {
        ports.revokeGpuMember(b.cluster(),b.id());
        markPolicy(b,false);
    }

    boolean policyCurrent(String cluster, long id, int port) {
        return ports.gpuPolicyCurrent(cluster,id,port,settings.getPolicyMaxAgeSeconds());
    }

    void withLock(Binding b, Runnable action) {
        withLockedMembers(b, () -> { action.run(); return null; });
    }

    <T> T withLockedMembers(Binding b, Supplier<T> action) {
        return separate.execute(status -> {
            ports.lockGpuMembers();
            var members = active();
            requireSameIngress(b, members);
            if (members.stream().noneMatch(m -> b.cluster().equals(m.getTargetId())))
                throw new IllegalStateException("GPU 准入成员已变化，请重试");
            return action.get();
        });
    }

    /** 集群短暂失联时仍可使用上一次快照，不在其他集群的回调中跨集群探测。 */
    Set<String> allowed(Binding b, boolean excludingTarget) {
        var members = active();
        requireSameIngress(b, members);
        var ips = new TreeSet<String>();
        for (var m : members) {
            if (m.isRevoking() || excludingTarget && b.cluster().equals(m.getTargetId())) continue;
            ips.addAll(List.of(m.getSourceIps().split(",", -1)));
        }
        return Set.copyOf(ips);
    }

    void forget(Binding b) {
        if (ports.deleteGpuMember(b.cluster(), b.id()) != 1)
            throw new IllegalStateException("共享入口成员已变化，请重试");
    }

    // 远端 dry-run 可能长时间阻塞。仅在获取、续约和释放时更新成员行。
    void claimSync(String cluster, String owner) {
        if (ports.claimGpuSync(cluster, owner) != 1)
            throw new IllegalStateException("该集群正在同步或登记已变化，请稍后刷新");
    }

    void releaseSync(String cluster, String owner) {
        ports.releaseGpuSync(cluster, owner);
    }
}
