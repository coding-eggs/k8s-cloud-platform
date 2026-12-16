package com.coding.k8sserver.services;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Consumer;

/** 与业务应用共用同一张分配表、唯一约束和冷却期。HTTPS_R 不由应用 ListenerSet 同步任务发布。 */
@Component
class GpuAdmissionPorts {
    static final String OWNER = "GPU_ADMISSION";
    static final String APP = "gpu-admission";
    static final String NS = "istio-system";
    static final String SERVICE = "external-gateway";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final K8sClusterMapper clusters;
    private final PlatformIngressPortMapper ports;
    private final PlatformComponentOperationMapper components;
    private final KubernetesClientFactory clients;
    private final GpuQuotaWebhookProperties settings;
    private final TransactionTemplate separate;

    GpuAdmissionPorts(K8sClusterMapper clusters, PlatformIngressPortMapper ports,
                      PlatformComponentOperationMapper components, KubernetesClientFactory clients,
                      GpuQuotaWebhookProperties settings, PlatformTransactionManager manager) {
        this.clusters = clusters;
        this.ports = ports;
        this.components = components;
        this.clients = clients;
        this.settings = settings;
        this.separate = new TransactionTemplate(manager);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    record Binding(String management, String cluster, int port, KubernetesClient client) {}

    static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("无效的集群 ID");
    }

    List<PlatformIngressPort> active() { return ports.activeGpuAdmissions(); }

    private String management() {
        String id = clusters.activeManagementId();
        if (id == null || id.isBlank()) throw new IllegalStateException("请先设置并启用管理集群");
        return id;
    }

    Binding find(String cluster) {
        validateId(cluster);
        var row = ports.selectActiveByService(APP, cluster);
        return row == null ? null : binding(row, cluster);
    }

    private Binding binding(PlatformIngressPort row, String cluster) {
        if (row == null || !OWNER.equals(row.getOwnerKind()) || !cluster.equals(row.getServiceKey())
                || !APP.equals(row.getAppId()) || !"HTTPS_R".equals(row.getProtocol())
                || !settings.backendNamespace().equals(row.getNamespace()) || !management().equals(row.getClusterId()))
            throw new IllegalStateException("GPU 准入端口归属已变化，请检查管理集群和端口分配");
        return new Binding(row.getClusterId(), cluster, row.getPort(), clients.getAdminClient(row.getClusterId()));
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

    /** 只读预检与正式分配共用选端口逻辑，不根据业务请求指定管理端口。 */
    Binding preview(String cluster) {
        validateId(cluster);
        return choose(cluster, false);
    }

    private Binding choose(String cluster, boolean reserve) {
        var held = find(cluster);
        if (held != null) {
            verify(held);
            return held;
        }
        String id = management();
        if (components.countRunning(id, "istio") > 0) throw new IllegalStateException("请等待管理集群的 Istio 操作完成");
        var last = components.selectLatestSuccess(id, "istio");
        if (last == null || last.getValuesSnapshot() == null) throw new IllegalStateException("管理集群未配置 Istio 应用端口池");
        var pool = JSON.readTree(last.getValuesSnapshot()).at("/external-gateway/platform/ingressPortPool");
        int from = pool.path("from").asInt(0), to = pool.path("to").asInt(0);
        if (from < 1 || to < from || to > 65535) throw new IllegalStateException("管理集群未配置 Istio 应用端口池");
        var client = clients.getAdminClient(id);
        var rows = new HashMap<Integer, PlatformIngressPort>();
        for (var p : ports.selectByCluster(id)) rows.put(p.getPort(), p);
        var now = new Date();
        var cutoff = new Date(now.getTime() - Duration.ofMinutes(10).toMillis());
        for (int port : declared(service(client)).subSet(from, true, to, true)) {
            var old = rows.get(port);
            if (old != null && (!PlatformIngressPort.RELEASED.equals(old.getStatus()) || old.getReleasedAt() == null
                    || !old.getReleasedAt().before(cutoff))) continue;
            if (reserve) {
                var row = new PlatformIngressPort();
                row.setClusterId(id);
                row.setNamespace(settings.backendNamespace());
                row.setOwnerKind(OWNER);
                row.setServiceKey(cluster);
                row.setAppId(APP);
                row.setProtocol("HTTPS_R");
                row.setPort(port);
                row.setCreatedAt(now);
                row.setUpdatedAt(now);
                if (old == null) ports.insert(row);
                else {
                    row.setId(old.getId());
                    row.setCooldownCutoff(cutoff);
                    if (ports.reactivate(row) != 1) continue;
                }
            }
            return new Binding(id, cluster, port, client);
        }
        throw new IllegalStateException("Istio 应用端口池没有可用的独占 NodePort，请核对 external-gateway");
    }

    /** 先独立提交预留，再持行锁写集群。网络超时不能让其他应用抢到仍有策略的端口。 */
    void withLock(String cluster, boolean reserve, Consumer<Binding> task) {
        validateId(cluster);
        if (reserve) {
            for (int attempt = 0; ; attempt++) {
                try {
                    separate.executeWithoutResult(status -> choose(cluster, true));
                    break;
                } catch (DuplicateKeyException race) {
                    if (attempt >= 2) throw new IllegalStateException("回调端口分配冲突，请重试");
                }
            }
        }
        separate.executeWithoutResult(status -> {
            var row = ports.lockGpuAdmission(cluster);
            if (row != null || reserve) task.accept(binding(row, cluster));
        });
    }

    void release(Binding b) {
        if (ports.releaseService(APP, b.cluster(), new Date()) != 1)
            throw new IllegalStateException("GPU 回调端口归属已变化，释放失败");
    }
}
