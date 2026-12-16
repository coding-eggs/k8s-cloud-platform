package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.google.common.net.InetAddresses;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * After upstream TLS termination, only dedicated, per-cluster peers are trusted;
 * shared SNAT, proxies and tenant-controlled host networking break this boundary.
 */
@Component
@RequiredArgsConstructor
public class GpuQuotaWebhookSources {
    private final GpuQuotaWebhookProperties settings;
    private final KubernetesClientFactory clients;
    private volatile Snapshot local;
    @org.springframework.beans.factory.annotation.Autowired
    private GpuAdmissionGateway gateway;

    /** 网关只能在专属路由上设置集群头。请求头本身不构成凭据。 */
    public String verifiedCluster(String path, String peer, jakarta.servlet.http.HttpServletRequest request) {
        if (!path.matches(GpuAdmissionRoute.KEY)) return allows(path, peer) ? path : null;
        var values = request.getHeaders(GpuAdmissionRoute.HEADER);
        if (values == null || !values.hasMoreElements()) return null;
        String marker = values.nextElement();
        return !values.hasMoreElements() && gateway.allows(marker, path, peer)
                ? marker.substring(0, marker.indexOf('.')) : null;
    }

    public boolean allows(String cluster, String peer) {
        if (peer == null || !InetAddresses.isInetAddress(peer) || !settings.hasEndpoint(cluster)) return false;
        if (!settings.localService(cluster) && !settings.getSourceIps().containsKey(cluster)) return false;
        return addresses(cluster).contains(InetAddresses.forString(peer));
    }

    /** Also checked before creating a failurePolicy=Fail webhook. */
    Set<InetAddress> addresses(String cluster) {
        var configured = settings.getSourceIps();
        var allowed = new HashSet<InetAddress>();
        var others = new HashSet<InetAddress>();
        configured.forEach((id, values) -> {
            for (String raw : values.split(",", -1)) {
                if (!InetAddresses.isInetAddress(raw.strip()))
                    throw new IllegalStateException("GPU 准入 source-ips 只接受独占的 IP 地址，请核对集群 " + id);
                (id.equals(cluster) ? allowed : others).add(InetAddresses.forString(raw.strip()));
            }
        });
        String localId = settings.getServiceClusterId();
        if (!localId.isBlank() && !configured.containsKey(localId)) {
            if (settings.localService(cluster)) allowed.addAll(localControlPlane(localId));
            else if (!allowed.isEmpty()) others.addAll(localControlPlane(localId));
        }
        if (allowed.isEmpty())
            throw new IllegalStateException("没有可用的 GPU 准入来源，请检查控制面地址或为该集群配置 source-ips");
        if (allowed.stream().anyMatch(others::contains))
            throw new IllegalStateException("GPU 准入来源地址不能由多个集群共用");
        return allowed;
    }

    // Only the configured local cluster may trigger a Kubernetes lookup. Never learn
    // allowed addresses from an incoming probe, a forwarding header or an arbitrary cluster ID.
    private Set<InetAddress> localControlPlane(String cluster) {
        var cached = local;
        if (cached != null && System.nanoTime() - cached.created() < TimeUnit.SECONDS.toNanos(15))
            return cached.addresses();
        var slices = clients.getAdminClient(cluster).discovery().v1().endpointSlices().inNamespace("default")
                .withLabel("kubernetes.io/service-name", "kubernetes").list().getItems();
        var addresses = readyAddresses(slices);
        local = new Snapshot(System.nanoTime(), addresses);
        return addresses;
    }

    static Set<InetAddress> readyAddresses(List<EndpointSlice> slices) {
        var addresses = new HashSet<InetAddress>();
        for (var slice : slices) {
            if (!"IPv4".equals(slice.getAddressType()) && !"IPv6".equals(slice.getAddressType())) continue;
            for (var endpoint : slice.getEndpoints()) {
                var conditions = endpoint.getConditions();
                if (conditions == null || !Boolean.TRUE.equals(conditions.getReady())
                        || Boolean.TRUE.equals(conditions.getTerminating())) continue;
                for (String address : endpoint.getAddresses()) {
                    if (InetAddresses.isInetAddress(address)) addresses.add(InetAddresses.forString(address));
                }
            }
        }
        return Set.copyOf(addresses);
    }

    private record Snapshot(long created, Set<InetAddress> addresses) {}
}
