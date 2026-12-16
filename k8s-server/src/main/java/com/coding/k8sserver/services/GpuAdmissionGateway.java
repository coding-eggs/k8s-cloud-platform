package com.coding.k8sserver.services;

import com.coding.common.security.ControlPlaneScheduling;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.coding.k8sserver.services.GpuAdmissionPorts.Binding;
import com.google.common.net.InetAddresses;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.coding.k8sserver.services.GpuAdmissionRoute.*;

/** 集群共用回调入口，命名空间独立注册。只有管理操作能创建或修复资源。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GpuAdmissionGateway {
    static final String EXTRA_IPS = "platform.coding.com/gpu-admission-extra-ips";
    private final KubernetesClientFactory clients;
    private final K8sClusterMapper clusters;
    private final GpuAdmissionPorts ports;
    private final GpuAdmissionRoute routes;
    private final GpuAdmissionNetworkPolicy network;
    private final GpuQuotaWebhookProperties settings;

    private record Trust(String binding, String marker, Set<InetAddress> peers, long issued) {}
    private final ConcurrentHashMap<String, Trust> cache = new ConcurrentHashMap<>();

    static Set<InetAddress> endpoints(KubernetesClient client, String namespace, String service) {
        var slices = client.discovery().v1().endpointSlices().inNamespace(namespace)
                .withLabel("kubernetes.io/service-name", service).list().getItems();
        var ips = GpuQuotaWebhookSources.readyAddresses(slices);
        if (ips.isEmpty()) throw new IllegalStateException("未发现可用的 " + namespace + "/" + service + " 端点");
        return ips;
    }

    private Set<String> sources(String cluster) {
        if (!Boolean.FALSE.equals(clusters.selectAllowTenantControlPlaneScheduling(cluster)))
            throw new IllegalStateException("请先禁止租户调度到该集群的控制面节点，再启用 GPU 准入");
        var client = clients.getAdminClient(cluster);
        var ready = endpoints(client, "default", "kubernetes");
        var sources = new HashSet<>(ready);
        // 仅扩展与原始就绪端点匹配的控制面。不能用补充 IP 继续匹配其他节点。
        for (String role : ControlPlaneScheduling.ROLE_KEYS) {
            for (var node : client.nodes().withLabel(role).list().getItems()) {
                var meta = node.getMetadata();
                if (meta == null || meta.getDeletionTimestamp() != null || !meta.getLabels().containsKey(role)
                        || node.getStatus() == null || node.getStatus().getAddresses() == null) continue;
                var addresses = new HashSet<InetAddress>();
                for (var entry : node.getStatus().getAddresses()) {
                    if (!"InternalIP".equals(entry.getType()) && !"ExternalIP".equals(entry.getType())) continue;
                    String ip = entry.getAddress();
                    if (ip != null && InetAddresses.isInetAddress(ip)) addresses.add(InetAddresses.forString(ip));
                }
                if (addresses.stream().noneMatch(ready::contains)) continue;
                sources.addAll(addresses);
                String extra = meta.getAnnotations().get(EXTRA_IPS);
                if (extra == null || extra.isBlank()) continue;
                for (String value : extra.split(",", -1)) {
                    String ip = value.strip();
                    if (!InetAddresses.isInetAddress(ip))
                        throw new IllegalStateException("节点 " + meta.getName() + " 的 " + EXTRA_IPS + " 只接受逗号分隔的单个 IP 地址");
                    sources.add(InetAddresses.forString(ip));
                }
            }
        }
        var result = new HashSet<String>();
        sources.forEach(ip -> result.add(InetAddresses.toAddrString(ip)));
        return Set.copyOf(result);
    }

    WebhookClientConfig preview(String cluster) {
        var b = ports.preview(cluster);
        sources(cluster);
        network.preflight(b.client());
        return settings.gatewayConfig(routes.target(b).tls().hostname(), b.port(), newBinding());
    }

    WebhookClientConfig current(String cluster) {
        var b = ports.find(cluster);
        if (b == null) throw new IllegalStateException("尚未为集群分配 GPU 准入入口");
        String binding = routes.currentBinding(b);
        if (binding == null) throw new IllegalStateException("GPU 回调路由尚未就绪");
        return settings.gatewayConfig(routes.target(b).tls().hostname(), b.port(), binding);
    }

    /** 在占用端口之前检查基础条件。持有分配行锁期间注册，防止另一 NS 的清理抢先释放。 */
    void install(String cluster, Consumer<WebhookClientConfig> register) {
        preview(cluster);
        ports.withLock(cluster, true, b -> {
            var config = ensure(b, hooks(cluster));
            try {
                register.accept(config);
            } catch (RuntimeException failure) {
                cache.remove(cluster);
                throw failure;
            }
        });
    }

    private WebhookClientConfig ensure(Binding b, List<ValidatingWebhookConfiguration> hooks) {
        cache.remove(b.cluster());
        GpuAdmissionPorts.verify(b);
        var target = routes.target(b);
        String binding = recoverBinding(hooks, b.port());
        if (binding == null) binding = routes.currentBinding(b);
        if (binding == null) binding = newBinding();
        var desired = settings.gatewayConfig(target.tls().hostname(), b.port(), binding);
        for (var hook : hooks) {
            String url = hook.getWebhooks().getFirst().getClientConfig().getUrl();
            if (url != null && url.contains(PATH + "gw-") && !desired.getUrl().equals(url))
                throw new IllegalStateException("网关域名或回调端口已变化，请在迁移准入入口前恢复原配置");
        }
        network.ensure(b.client(), b.cluster(), b.port(), sources(b.cluster()));
        routes.ensure(b, target, binding);
        routes.verify(b, target, binding);
        return desired;
    }

    /** 管理资源误删后从仍有效的注册恢复同一入口，禁止分裂成两套不同的集群标识。 */
    static String recoverBinding(List<ValidatingWebhookConfiguration> hooks, int port) {
        String binding = null;
        for (var hook : hooks) {
            if (hook.getWebhooks().size() != 1 || hook.getWebhooks().getFirst().getClientConfig() == null)
                throw new IllegalStateException("已有 GPU Webhook 配置异常");
            String url = hook.getWebhooks().getFirst().getClientConfig().getUrl();
            if (url == null) continue;
            var uri = URI.create(url);
            String path = uri.getRawPath();
            if (path == null || !path.startsWith(PATH + "gw-")) continue;
            String next = path.substring(PATH.length());
            if (!next.matches(KEY) || uri.getPort() != port || binding != null && !binding.equals(next))
                throw new IllegalStateException("同一集群的 GPU 准入回调入口不一致");
            binding = next;
        }
        return binding;
    }

    /** 不接受转发头提供的 IP。路由标识、固定集群头、真实网关 Pod 来源及策略必须同时匹配。 */
    public boolean allows(String marker, String binding, String peer) {
        if (marker == null || marker.indexOf('.') < 1) return false;
        String cluster = marker.substring(0, marker.indexOf('.'));
        if (!cluster.matches("[A-Za-z0-9_-]{1,64}") || !validMarker(marker, cluster) || !settings.useGateway(cluster)
                || peer == null || !InetAddresses.isInetAddress(peer) || binding == null || !binding.matches(KEY)) return false;
        var addr = InetAddresses.forString(peer);
        var trust = cache.get(cluster);
        if (trust == null || System.nanoTime() - trust.issued() >= TimeUnit.SECONDS.toNanos(10)) {
            var b = ports.find(cluster);
            if (b == null) return false;
            var peers = endpoints(b.client(), GpuAdmissionPorts.NS, GpuAdmissionPorts.SERVICE);
            if (!peers.contains(addr)) return false;
            String actual = routes.currentBinding(b);
            if (!sameBinding(actual, binding)) return false;
            GpuAdmissionPorts.verify(b);
            network.verify(b.client(), cluster, b.port(), sources(cluster));
            String expected = routes.verify(b, routes.target(b), actual);
            trust = new Trust(actual, expected, peers, System.nanoTime());
            cache.put(cluster, trust);
        }
        return trust.peers().contains(addr) && sameBinding(trust.binding(), binding) && sameBinding(trust.marker(), marker);
    }

    static boolean sameBinding(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private List<ValidatingWebhookConfiguration> hooks(String cluster) {
        return clients.getAdminClient(cluster).admissionRegistration().v1().validatingWebhookConfigurations()
                .withLabel("app.kubernetes.io/managed-by", "platform-gpu-quota").list().getItems();
    }

    void cleanupIfUnused(String cluster) {
        ports.withLock(cluster, false, b -> {
            if (hooks(cluster).isEmpty()) cleanup(b);
        });
    }

    private void cleanup(Binding b) {
        // 即使有人移除了 managed-by 标签，也不能将 API Server 仍在引用的端口释放给其他应用。
        var all = clients.getAdminClient(b.cluster()).admissionRegistration().v1()
                .validatingWebhookConfigurations().list().getItems();
        for (var hook : all) for (var web : hook.getWebhooks()) {
            if (web.getClientConfig() == null || web.getClientConfig().getUrl() == null) continue;
            var uri = URI.create(web.getClientConfig().getUrl());
            if (uri.getPort() == b.port() && uri.getPath().startsWith(PATH + "gw-"))
                throw new IllegalStateException("仍有 Webhook 引用 GPU 回调端口，暂不能回收");
        }
        cache.remove(b.cluster());
        routes.remove(b);
        network.remove(b.client(), b.cluster(), b.port());
        ports.release(b);
    }

    /** 复用已有的 GPU 对账周期。只访问在分配表中有专属入口的集群。 */
    void reconcile(String changedCluster) {
        for (var row : ports.active()) {
            String cluster = row.getServiceKey();
            if (changedCluster != null && !changedCluster.equals(cluster)
                    && !changedCluster.equals(row.getClusterId())) continue;
            try {
                ports.withLock(cluster, false, b -> {
                    var hooks = hooks(cluster);
                    if (hooks.isEmpty()) cleanup(b);
                    else if (settings.useGateway(cluster)) ensure(b, hooks);
                });
            } catch (RuntimeException e) {
                cache.remove(cluster);
                log.warn("GPU 回调入口未同步，集群 {}，请核对控制面、Calico 和 Istio，原因类型 {}",
                        cluster, e.getClass().getSimpleName());
            }
        }
    }

    String policy(String cluster) { return network.name(cluster); }
}
