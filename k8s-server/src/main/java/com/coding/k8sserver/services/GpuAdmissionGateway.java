package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuAdmissionDTO.Sync;
import java.util.ArrayList;
import java.util.UUID;
import com.coding.common.security.ControlPlaneScheduling;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.system.GpuAdmissionMember;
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
    static final String SHARED_POLICY = "shared";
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
        if (b == null) throw new IllegalStateException("该集群尚未关联 k8s-server 的 HTTPS 入口");
        String binding = routes.currentBinding(b);
        if (binding == null) throw new IllegalStateException("GPU 回调路由尚未就绪");
        return settings.gatewayConfig(routes.target(b).tls().hostname(), b.port(), binding);
    }

    /** 先登记地址，再在准入成员锁内同步共享策略和本集群路由。 */
    void install(String cluster, Consumer<WebhookClientConfig> register) {
        var b = ports.preview(cluster);
        var addresses = sources(cluster);
        network.preflight(b.client());
        routes.target(b);
        ports.remember(b, addresses, true);
        ports.withLock(b, () -> {
            var config = ensure(b, hooks(cluster), false);
            try {
                register.accept(config);
            } catch (RuntimeException failure) {
                cache.remove(cluster);
                throw failure;
            }
        });
    }

    private WebhookClientConfig ensure(Binding b, List<ValidatingWebhookConfiguration> hooks, boolean moving) {
        cache.remove(b.cluster());
        GpuAdmissionPorts.verify(b);
        var target = routes.target(b);
        String binding = moving ? routes.currentBinding(b) : null;
        if (binding == null) binding = recoverBinding(hooks, moving ? 0 : b.port());
        if (binding == null) binding = routes.currentBinding(b);
        if (binding == null) binding = newBinding();
        var desired = settings.gatewayConfig(target.tls().hostname(), b.port(), binding);
        for (var hook : hooks) {
            String url = hook.getWebhooks().getFirst().getClientConfig().getUrl();
            if (!moving && url != null && url.contains(PATH + "gw-") && !desired.getUrl().equals(url))
                throw new IllegalStateException("网关入口已变化，请等待后台完成准入同步后重试");
        }
        network.ensure(b.client(), SHARED_POLICY, b.port(), ports.allowed(b, false));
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
            if (!next.matches(KEY) || uri.getPort() < 1 || (port > 0 && uri.getPort() != port) || (binding != null && !binding.equals(next)))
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
            if (!Boolean.FALSE.equals(clusters.selectAllowTenantControlPlaneScheduling(cluster))) return false;
            var b = ports.find(cluster);
            if (b == null) return false;
            var peers = endpoints(b.client(), GpuAdmissionPorts.NS, GpuAdmissionPorts.SERVICE);
            if (!peers.contains(addr)) return false;
            String actual = routes.currentBinding(b);
            if (!sameBinding(actual, binding)) return false;
            GpuAdmissionPorts.verify(b);
            network.verify(b.client(), SHARED_POLICY, b.port(), ports.allowed(b, false));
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
        var b = ports.find(cluster);
        if (b != null) ports.withLock(b, () -> {
            if (hooks(cluster).isEmpty()) cleanup(b);
        });
    }

    private void cleanup(Binding b) {
        // 即使有人移除了 managed-by 标签，也不能删除 API Server 仍在引用的回调路由。
        var all = clients.getAdminClient(b.cluster()).admissionRegistration().v1()
                .validatingWebhookConfigurations().list().getItems();
        for (var hook : all) for (var web : hook.getWebhooks()) {
            if (web.getClientConfig() == null || web.getClientConfig().getUrl() == null) continue;
            var uri = URI.create(web.getClientConfig().getUrl());
            if (uri.getPath().startsWith(PATH + "gw-"))
                throw new IllegalStateException("仍有 Webhook 引用 GPU 回调，暂不能撤销来源");
        }
        cache.remove(b.cluster());
        routes.remove(b);
        if (!ports.missing(b)) {
            var remaining = ports.allowed(b, true);
            if (remaining.isEmpty() || !b.samePort(ports.published(b))) network.remove(b.client(), SHARED_POLICY, b.port());
            else network.ensure(b.client(), SHARED_POLICY, b.port(), remaining);
        }
        ports.forget(b);
    }

    /** 一轮只发现一次应用入口。先在管理集群切换策略，再逐集群迁移 Webhook。 */
    void reconcile() {
        var members = ports.active();
        if (members.isEmpty()) return;
        var previous = ports.binding(members.getFirst(), members.getFirst().getTargetId());
        if (refreshIngress(previous, members)) members = ports.active();
        for (var row : members) {
            try {
                syncTarget(row, false);
            } catch (RuntimeException e) {
                cache.remove(row.getTargetId());
                log.warn("GPU 回调入口未同步，集群 {}，原因类型 {}", row.getTargetId(), e.getClass().getSimpleName());
            }
        }
    }

    Sync sync(String cluster) {
        var members = ports.active();
        var row = member(members, cluster);
        if (!settings.useGateway(cluster)) throw new IllegalStateException("直连模式不支持网关同步");
        if (refreshIngress(ports.binding(row, cluster), members)) row = member(ports.active(), cluster);
        return syncTarget(row, true);
    }

    private static GpuAdmissionMember member(List<GpuAdmissionMember> rows, String cluster) {
        return rows.stream().filter(m -> cluster.equals(m.getTargetId())).findFirst()
                .orElseThrow(() -> new IllegalStateException("未登记 GPU 准入"));
    }

    private Sync syncTarget(GpuAdmissionMember row, boolean manual) {
        String cluster = row.getTargetId();
        String owner = UUID.randomUUID().toString();
        ports.claimSync(cluster, owner);
        try {
            row = member(ports.active(), cluster);
            var b = ports.binding(row, cluster);
            boolean moving = "PENDING".equals(row.getSyncState());
            if (moving && settings.useGateway(cluster)) {
                // 目标集群离线时也要将共享入口上的路由迁往新监听。
                ports.withLock(b, () -> {
                    String path = routes.currentBinding(b);
                    if (path != null && !ports.missing(b) && b.samePort(ports.published(b))) {
                        network.ensure(b.client(), SHARED_POLICY, b.port(), ports.allowed(b, false));
                        routes.ensure(b, routes.target(b), path);
                    }
                });
            }
            var hooks = hooks(cluster);
            if (hooks.isEmpty()) {
                if (!manual) cleanupIfUnused(cluster);
                else throw new IllegalStateException("找不到托管的 GPU 准入规则");
            } else if (settings.useGateway(cluster) && !"MISSING".equals(row.getSyncState())) {
                if (!b.samePort(ports.published(b))) throw new IllegalStateException("入口已变化");
                boolean stale = hooks.stream().anyMatch(h -> wrongPort(h, b.port()));
                ports.remember(b, sources(cluster), false);
                var config = ports.withLockedMembers(b, () -> ensure(b, hooks, moving || stale));
                if (moving || stale || manual) return moveWebhooks(b, hooks, config, owner, moving);
            } else if (manual) throw new IllegalStateException("当前无法确认入口");
            return new Sync(List.of(), List.of());
        } finally {
            ports.releaseSync(cluster, owner);
        }
    }

    private static boolean wrongPort(ValidatingWebhookConfiguration hook, int port) {
        if (hook.getWebhooks().size() != 1 || hook.getWebhooks().getFirst().getClientConfig() == null) return false;
        String url = hook.getWebhooks().getFirst().getClientConfig().getUrl();
        if (url == null || !url.contains(PATH + "gw-")) return false;
        try { return URI.create(url).getPort() != port; }
        catch (IllegalArgumentException invalid) { return true; }
    }

    private boolean refreshIngress(Binding previous, List<GpuAdmissionMember> members) {
        var next = ports.published(previous);
        boolean missing = "MISSING".equals(members.getFirst().getSyncState());
        if (next == null) {
            if (missing) return false;
            suspend(previous);
            return true;
        }
        boolean changed = !previous.samePort(next);
        if (!changed && !missing) return false;
        try {
            GpuAdmissionPorts.verify(next);
            routes.target(next);
        } catch (RuntimeException failure) {
            // 旧端口已经释放，新路由可能还在发布。不能继续拦截旧端口的新业务。
            if (changed && !missing) suspend(previous);
            throw failure;
        }
        ports.withLock(previous, () -> {
            if (!next.samePort(ports.published(previous))) throw new IllegalStateException("HTTPS 入口在同步期间再次变化");
            network.move(next.client(), SHARED_POLICY, previous.port(), next.port(), ports.allowed(previous, false));
            ports.transition(previous, next, "PENDING");
        });
        cache.clear();
        log.info("GPU 共享入口已更新，管理集群 {}，端口 {} -> {}，等待核验各集群 Webhook",
                next.management(), previous.port(), next.port());
        return true;
    }

    private void suspend(Binding previous) {
        ports.withLock(previous, () -> {
            if (previous.samePort(ports.published(previous))) throw new IllegalStateException("原 HTTPS 入口已恢复，等待重新核验");
            for (var member : ports.active()) routes.remove(ports.binding(member, member.getTargetId()));
            network.remove(previous.client(), SHARED_POLICY, previous.port());
            ports.transition(previous, previous, "MISSING");
        });
        cache.clear();
        log.warn("GPU 准入入口不可用，已撤销旧端口 {} 的来源策略及回调路由，等待原应用恢复 HTTPS", previous.port());
    }

    private Sync moveWebhooks(Binding b, List<ValidatingWebhookConfiguration> hooks, WebhookClientConfig next,
                              String owner, boolean moving) {
        var client = clients.getAdminClient(b.cluster());
        var ok = new ArrayList<String>();
        var failed = new ArrayList<String>();
        for (var hook : hooks) {
            if (!moving && !wrongPort(hook,b.port())) continue;
            ports.claimSync(b.cluster(), owner);
            if (!b.samePort(ports.published(b))) throw new IllegalStateException("入口已变化，请重试");
            var meta = hook.getMetadata();
            String namespace = meta != null && meta.getOwnerReferences().size() == 1
                    ? meta.getOwnerReferences().getFirst().getName() : "未知命名空间";
            try {
                GpuQuotaWebhookRegistration.moveEndpoint(client, hook, next);
                ok.add(namespace);
            } catch (RuntimeException e) {
                failed.add(namespace + "（规则归属、地址或回调核验失败）");
            }
        }
        if (!b.samePort(ports.published(b))) throw new IllegalStateException("入口已变化，请重试");
        ports.claimSync(b.cluster(), owner);
        if (failed.isEmpty() && !ok.isEmpty() && moving) ports.complete(b);
        if (!failed.isEmpty()) log.warn("GPU 回调核验失败，集群 {}，命名空间 {}", b.cluster(), failed);
        return new Sync(ok, failed);
    }

    String policy() { return network.name(SHARED_POLICY); }
}
