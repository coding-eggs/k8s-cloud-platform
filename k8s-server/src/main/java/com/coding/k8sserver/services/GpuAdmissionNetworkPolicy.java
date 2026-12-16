package com.coding.k8sserver.services;

import com.coding.k8score.operations.calico.CalicoPolicyApi;
import com.google.common.net.InetAddresses;
import com.google.common.hash.Hashing;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 所有目标集群在管理集群共用一条策略，只匹配从自动主机端点进入的应用 HTTPS NodePort。
 * 最后一个集群停用时移除策略，应用端口和监听仍由应用管理。
 */
@Component
public class GpuAdmissionNetworkPolicy {
    private static final String CREATED_BY = "projectcalico.org/created-by";
    private static final String AUTO_HEP = "calico-kube-controllers";
    private static final String OWNER = "platform.coding/managed-by";
    private static final String MANAGER = "gpu-admission";
    private static final String CLUSTER = "platform.coding/gpu-admission-cluster";
    private static final String NODE_PORT = "platform.coding/gpu-admission-node-port";
    private static final String TIER = "projectcalico.org/tier";

    public String name(String clusterId) {
        if (clusterId == null || !clusterId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("GPU 准入集群 ID 无效");
        }
        return "platform-gpu-admission-" + Hashing.sha256().hashString(clusterId, StandardCharsets.UTF_8)
                .toString().substring(0, 32);
    }

    public void ensure(KubernetesClient management, String clusterId, int nodePort, Set<String> allowedIPs) {
        reconcile(management, clusterId, nodePort, allowedIPs, true, nodePort);
    }

    /** 原地替换共享策略。只接受上一次记录的端口，或重试时已写入的新端口。 */
    void move(KubernetesClient management, String owner, int previous, int next, Set<String> allowedIPs) {
        checkPort(previous);
        reconcile(management, owner, next, allowedIPs, true, previous);
    }

    /** 回调验证只能读，不能按回调请求创建、修复或放宽策略。 */
    public void verify(KubernetesClient management, String clusterId, int nodePort, Set<String> allowedIPs) {
        reconcile(management, clusterId, nodePort, allowedIPs, false, nodePort);
    }

    private void reconcile(KubernetesClient client, String clusterId, int nodePort, Set<String> allowedIPs,
                           boolean write, int previous) {
        String logicalName = name(clusterId);
        var expected = spec(nodePort, allowedIPs);
        var api = CalicoPolicyApi.resolve(client);
        requireHostEndpoints(client, api);

        var policies = client.genericKubernetesResources(api.globalNetworkPolicies());
        String storedName = api.policyName(logicalName, "default");
        var policy = policies.withName(storedName).get();
        if (policy != null) {
            var annotations = policy.getMetadata().getAnnotations();
            boolean moving = previous != nodePort && annotations != null
                    && Integer.toString(previous).equals(annotations.get(NODE_PORT));
            checkOwner(policy, clusterId, moving ? previous : nodePort);
            if (!moving && matches(policy, expected)) return;
        }
        if (!write) throw new IllegalStateException("GPU 准入来源策略不存在或与当前控制面不一致：" + storedName);

        if (policy == null) {
            policy = new GenericKubernetesResource();
            policy.setKind("GlobalNetworkPolicy");
            policy.setApiVersion(api.apiVersion());
            policy.setMetadata(new ObjectMetaBuilder().withName(storedName)
                    .addToLabels(OWNER, MANAGER).addToLabels(TIER, "default")
                    .addToAnnotations(CLUSTER, clusterId).addToAnnotations(NODE_PORT, Integer.toString(nodePort)).build());
            policy.setAdditionalProperty("spec", expected);
            policies.resource(policy).create();
        } else {
            // 原地替换规则，不能先删后建，否则已有端口会短暂失去保护。
            policy.getMetadata().getLabels().put(TIER, "default");
            policy.getMetadata().getAnnotations().put(NODE_PORT, Integer.toString(nodePort));
            policy.setAdditionalProperty("spec", expected);
            policies.resource(policy).lockResourceVersion().update();
        }

        var saved = policies.withName(storedName).get();
        if (saved == null) throw new IllegalStateException("未读到刚写入的 GPU 准入来源策略：" + storedName);
        checkOwner(saved, clusterId, nodePort);
        if (!matches(saved, expected)) throw new IllegalStateException("GPU 准入来源策略写入后核验失败：" + storedName);
    }

    public void remove(KubernetesClient management, String clusterId, int nodePort) {
        checkPort(nodePort);
        String logicalName = name(clusterId);
        var api = CalicoPolicyApi.resolve(management);
        var policies = management.genericKubernetesResources(api.globalNetworkPolicies());
        var resource = policies.withName(api.policyName(logicalName, "default"));
        var live = resource.get();
        if (live == null) return;
        checkOwner(live, clusterId, nodePort);
        policies.resource(live).lockResourceVersion().delete();
        if (resource.get() != null) throw new IllegalStateException("GPU 准入来源策略尚未移除，暂不能回收端口");
    }

    private static void checkOwner(GenericKubernetesResource policy, String cluster, int port) {
        var meta = policy.getMetadata();
        if (meta == null || meta.getDeletionTimestamp() != null || meta.getResourceVersion() == null
                || meta.getResourceVersion().isBlank() || meta.getLabels() == null || meta.getAnnotations() == null
                || !MANAGER.equals(meta.getLabels().get(OWNER)) || !cluster.equals(meta.getAnnotations().get(CLUSTER))
                || !Integer.toString(port).equals(meta.getAnnotations().get(NODE_PORT))) {
            throw new IllegalStateException("同名 GlobalNetworkPolicy 归属或端口不匹配，或正在删除，请核对 GPU 准入配置");
        }
    }

    void preflight(KubernetesClient client) {
        requireHostEndpoints(client, CalicoPolicyApi.resolve(client));
    }

    private static void requireHostEndpoints(KubernetesClient client, CalicoPolicyApi api) {
        var configType = new CustomResourceDefinitionContext.Builder()
                .withGroup(api.hostEndpoints().getGroup()).withVersion(api.hostEndpoints().getVersion())
                .withKind("KubeControllersConfiguration").withPlural("kubecontrollersconfigurations")
                .withScope("Cluster").build();
        var config = client.genericKubernetesResources(configType).withName("default").get();
        if (config == null || config.getMetadata().getDeletionTimestamp() != null
                || !"Enabled".equals(config.get("spec", "controllers", "node", "hostEndpoint", "autoCreate"))
                || "Disabled".equals(config.get("spec", "controllers", "node", "hostEndpoint", "createDefaultHostEndpoint"))) {
            throw new IllegalStateException("请先在管理集群开启 Calico 自动创建默认 HostEndpoint");
        }

        // Cluster 模式下未就绪、禁止调度或没有网关 Pod 的节点同样不能遗漏。
        Set<String> missing = new TreeSet<>();
        for (var node : client.nodes().list().getItems()) missing.add(node.getMetadata().getName());
        if (missing.isEmpty()) throw new IllegalStateException("管理集群无可核对的节点，无法确认 HostEndpoint 覆盖范围");
        var endpoints = client.genericKubernetesResources(api.hostEndpoints()).withLabel(CREATED_BY, AUTO_HEP).list();
        for (var endpoint : endpoints.getItems()) {
            var meta = endpoint.getMetadata();
            if (meta.getDeletionTimestamp() == null && meta.getLabels() != null
                    && AUTO_HEP.equals(meta.getLabels().get(CREATED_BY))
                    && "*".equals(endpoint.get("spec", "interfaceName"))
                    && endpoint.get("spec", "node") instanceof String node) {
                missing.remove(node);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("管理集群仍有 " + missing.size() + " 个节点缺少自动通配 HostEndpoint："
                    + String.join("、", missing.stream().limit(8).toList()));
        }
    }

    private static void checkPort(int port) {
        if (port < 1 || port > 65535) throw new IllegalArgumentException("GPU 准入专用 NodePort 无效");
    }

    static Map<String, Object> spec(int port, Set<String> addresses) {
        checkPort(port);
        if (addresses == null || addresses.isEmpty()) throw new IllegalArgumentException("GPU 准入控制面地址不能为空");
        var ipv4 = new TreeSet<String>();
        var ipv6 = new TreeSet<String>();
        for (String address : addresses) {
            if (address == null || address.contains("%") || !InetAddresses.isInetAddress(address)) {
                throw new IllegalArgumentException("GPU 准入来源必须为控制面的单个 IP 地址");
            }
            var ip = InetAddresses.forString(address);
            if (ip.isAnyLocalAddress() || ip.isLoopbackAddress() || ip.isMulticastAddress() || ip.isLinkLocalAddress()
                    || (ip instanceof Inet4Address && ((ip.getAddress()[0] & 255) == 0 || (ip.getAddress()[0] & 255) >= 240))) {
                throw new IllegalArgumentException("GPU 准入来源必须为可路由的控制面单播地址");
            }
            if (ip instanceof Inet4Address) ipv4.add(InetAddresses.toAddrString(ip) + "/32");
            else ipv6.add(InetAddresses.toAddrString(ip) + "/128");
        }

        var ingress = new ArrayList<Map<String, Object>>();
        var destination = Map.of("ports", List.of(port));
        // Calico 的一条规则不能混用 IPv4、IPv6。preDNAT 没有隐式拒绝，最后一条也必须限定端口。
        for (var nets : List.of(ipv4, ipv6)) {
            if (!nets.isEmpty()) ingress.add(Map.of("action", "Allow", "protocol", "TCP",
                    "source", Map.of("nets", List.copyOf(nets)), "destination", destination));
        }
        ingress.add(Map.of("action", "Deny", "protocol", "TCP", "destination", destination));
        return Map.of("tier", "default", "order", 0, "preDNAT", true, "applyOnForward", true,
                "selector", CREATED_BY + " == '" + AUTO_HEP + "'", "types", List.of("Ingress"), "ingress", ingress);
    }

    private static boolean matches(GenericKubernetesResource resource, Map<String, Object> expected) {
        if (!"default".equals(resource.getMetadata().getLabels().get(TIER))) return false;
        Object stored = resource.get("spec");
        if (expected.equals(stored)) return true;
        if (!(stored instanceof Map<?, ?> raw)) return false;
        // 部分聚合 API 将空的 EntityRule 序列化成 source: {}，并把 order 返回为 0.0。
        // 仅兼容这两处等价表示，拒绝额外的规则、非空的拒绝来源条件和其他任何字段漂移。
        var normalized = new LinkedHashMap<Object, Object>(raw);
        if (raw.get("order") instanceof Number order && order.doubleValue() == 0) normalized.put("order", 0);
        if (raw.get("ingress") instanceof List<?> rules && !rules.isEmpty()
                && rules.getLast() instanceof Map<?, ?> last && Map.of().equals(last.get("source"))) {
            var deny = new LinkedHashMap<>(last);
            deny.remove("source");
            var ingress = new ArrayList<Object>(rules);
            ingress.set(ingress.size() - 1, deny);
            normalized.put("ingress", ingress);
        }
        return expected.equals(normalized);
    }
}
