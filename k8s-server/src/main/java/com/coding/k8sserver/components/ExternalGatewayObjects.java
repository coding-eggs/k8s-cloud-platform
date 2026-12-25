package com.coding.k8sserver.components;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 对外入口的 Gateway CR（平台安装 Istio 时下发）。
 *
 * <p>背景（2026-10-20 实锤）：{@code istio-gateway} chart 只建 Deployment + Service，不建 Gateway CR。
 * 自建网关没有 {@code <网关名>-istio} 这个默认 Service，Istio 的 status 控制器就找不到承载它的 Service，
 * {@code Programmed=False / AddressNotUsable}。所以由组件负责建 CR 并写死绑定：
 * {@code spec.addresses = <service>.<namespace>.svc.cluster.local}。
 *
 * <p>listener 由安装表单的端口表派生（端口 = targetPort，即 Envoy 实际监听端口）：
 * HTTP 挂 HTTPRoute；HTTPS = Terminate + 证书 Secret；TLS = Passthrough；TCP/UDP 直通。
 */
public final class ExternalGatewayObjects {

    public static final CustomResourceDefinitionContext CRD =
            new CustomResourceDefinitionContext.Builder()
                    .withGroup("gateway.networking.k8s.io")
                    .withVersion("v1")
                    .withKind("Gateway")
                    .withPlural("gateways")
                    .withScope("Namespaced")
                    .build();

    public static final String CRD_NAME = "gateways.gateway.networking.k8s.io";

    /** Gateway API listener 支持的协议（Istio 实现） */
    public static final Set<String> PROTOCOLS = Set.of("HTTP", "HTTPS", "TLS", "TCP", "UDP");

    private ExternalGatewayObjects() {
    }

    /**
     * 组装外部网关所需的资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    public static GenericKubernetesResource build(String namespace, String name, String serviceName,
                                                  List<GatewayListenerDTO> listeners) {
        return buildWithSpecs(namespace, name, serviceName, listenerSpecs(listeners));
    }

    /** 把 listener DTO 转成 Gateway CR 的 listener 结构（纯函数，单测直接断言） */
    public static List<Map<String, Object>> listenerSpecs(List<GatewayListenerDTO> listeners) {
        List<Map<String, Object>> specs = new ArrayList<>();
        for (GatewayListenerDTO l : listeners) {
            Map<String, Object> m = listenerSpec(l);
            specs.add(m);
        }
        return specs;
    }

    /**
     * 按 listener 名合并：incoming 覆盖同名项，其余保留（顺序：先已有的，再新增的）。
     *
     * <p>组件们（Harbor 的 443、以后 S3 的 443）各自只带自己那一条，靠这个函数并进 Istio 的端口表。
     */
    public static List<Map<String, Object>> mergeByName(List<Map<String, Object>> existing,
                                                        List<Map<String, Object>> incoming) {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        if (existing != null) {
            for (Map<String, Object> l : existing) {
                merged.put(String.valueOf(l.get("name")), l);
            }
        }
        if (incoming != null) {
            for (Map<String, Object> l : incoming) {
                merged.put(String.valueOf(l.get("name")), l);
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** Istio 重放自己的端口表时，保留由 Harbor 独立合入的 443 监听，不能把已移除的普通端口带回来。 */
    public static List<Map<String, Object>> reconcileListeners(GenericKubernetesResource existing,
                                                               List<Map<String, Object>> incoming, boolean merge) {
        if (existing == null || !(existing.getAdditionalProperties().get("spec") instanceof Map<?, ?> spec)
                || !(spec.get("listeners") instanceof List<?> current)) {
            return incoming;
        }
        List<Map<String, Object>> keep = new ArrayList<>();
        for (Object item : current) {
            if (!(item instanceof Map<?, ?> listener)) {
                continue;
            }
            if (merge || "harbor-https".equals(listener.get("name")) && "HTTPS".equals(listener.get("protocol"))
                    && listener.get("port") instanceof Number port && port.intValue() == 443
                    && listener.get("hostname") instanceof String host && !host.isBlank()) {
                Map<String, Object> copy = new LinkedHashMap<>();
                listener.forEach((key, value) -> copy.put(String.valueOf(key), value));
                keep.add(copy);
            }
        }
        return mergeByName(keep, incoming);
    }

    /** 组装网关监听器及其协议配置。 */
    private static Map<String, Object> listenerSpec(GatewayListenerDTO l) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", l.getName());
            m.put("port", l.getPort());
            m.put("protocol", l.getProtocol());
            m.put("allowedRoutes", Map.of("namespaces", Map.of("from", "All")));
            if (l.getHostname() != null && !l.getHostname().isBlank()) {
                m.put("hostname", l.getHostname().trim());
            }
            if ("HTTPS".equals(l.getProtocol()) || "TLS".equals(l.getProtocol())) {
                String mode = l.getTlsMode();
                if (mode == null || mode.isBlank()) {
                    // 未显式指定：HTTPS 默认 Terminate（要有证书），TLS 默认 Passthrough
                    mode = "HTTPS".equals(l.getProtocol()) ? "Terminate" : "Passthrough";
                }
                if ("Passthrough".equals(mode)) {
                    m.put("tls", Map.of("mode", "Passthrough"));
                } else {
                    m.put("tls", Map.of(
                            "mode", "Terminate",
                            "certificateRefs", List.of(Map.of(
                                    "group", "",
                                    "kind", "Secret",
                                    "name", l.getTlsSecret()))));
                }
            }
        return m;
    }

    /** 现有 Gateway 的 allowedListeners matchLabels（合并路径保留用）；没有返回 null */
    public static Map<String, String> allowedListenerLabelsOf(GenericKubernetesResource existing) {
        if (existing == null || !(existing.getAdditionalProperties().get("spec") instanceof Map<?, ?> spec)
                || !(spec.get("allowedListeners") instanceof Map<?, ?> al)
                || !(al.get("namespaces") instanceof Map<?, ?> ns)
                || !(ns.get("selector") instanceof Map<?, ?> sel)
                || !(sel.get("matchLabels") instanceof Map<?, ?> labels)) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        labels.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        return out;
    }

    private static final String INGRESS_HOST = "platform.coding/ingress-https-hostname";
    private static final String INGRESS_SECRET = "platform.coding/ingress-https-secret";

    /** 只有组件更新网关时写入这两个非敏感字段。应用发布从父 Gateway 获取，避免租户指定任意 Secret。 */
    public static void setApplicationHttps(GenericKubernetesResource gateway, AppGatewayHttps.Settings settings) {
        if (settings != null) {
            gateway.setMetadata(new ObjectMetaBuilder(gateway.getMetadata())
                    .addToAnnotations(INGRESS_HOST, settings.hostname())
                    .addToAnnotations(INGRESS_SECRET, settings.secretName()).build());
        }
    }

    /** 兼容尚未配置证书的旧网关。仅缺少其中一项时拒绝使用不完整配置。 */
    public static AppGatewayHttps.Settings applicationHttps(GenericKubernetesResource gateway) {
        AppGatewayHttps.Settings configured = configuredHttps(gateway);
        return configured != null ? configured : AppGatewayHttps.DEFAULTS;
    }

    /** 判断外部网关是否配置了 HTTPS。 */
    public static AppGatewayHttps.Settings configuredHttps(GenericKubernetesResource gateway) {
        Map<String, String> annotations =
                gateway == null || gateway.getMetadata() == null ? null : gateway.getMetadata().getAnnotations();
        if (annotations == null || !annotations.containsKey(INGRESS_HOST) && !annotations.containsKey(INGRESS_SECRET)) {
            return null;
        }
        return new AppGatewayHttps.Settings(annotations.get(INGRESS_HOST), annotations.get(INGRESS_SECRET));
    }

    /** 低层构建：listener 已经是要写进 CR 的结构（合并路径用） */
    public static GenericKubernetesResource buildWithSpecs(String namespace, String name,
                                                           String serviceName,
                                                           List<Map<String, Object>> specs) {
        return buildWithSpecs(namespace, name, serviceName, specs, null);
    }

    /**
     * @param allowedListenerLabels 非空时写 {@code spec.allowedListeners}：只放行带这些标签的命名空间挂 ListenerSet
     *                              （应用端口池）；空 = 不写（Gateway API 默认不接受任何 ListenerSet）
     */
    public static GenericKubernetesResource buildWithSpecs(String namespace, String name,
                                                           String serviceName,
                                                           List<Map<String, Object>> specs,
                                                           Map<String, String> allowedListenerLabels) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("gatewayClassName", "istio");
        spec.put("addresses", List.of(Map.of(
                "type", "Hostname",
                "value", serviceName + "." + namespace + ".svc.cluster.local")));
        if (allowedListenerLabels != null && !allowedListenerLabels.isEmpty()) {
            spec.put("allowedListeners", Map.of("namespaces", Map.of(
                    "from", "Selector",
                    "selector", Map.of("matchLabels", new LinkedHashMap<>(allowedListenerLabels)))));
        }
        spec.put("listeners", specs);

        GenericKubernetesResource resource = new GenericKubernetesResource();
        resource.setApiVersion("gateway.networking.k8s.io/v1");
        resource.setKind("Gateway");
        resource.setMetadata(new ObjectMetaBuilder()
                .withName(name)
                .withNamespace(namespace)
                .addToLabels("platform.coding/managed", "true")
                .addToLabels("platform.coding/component", "istio")
                .build());
        resource.setAdditionalProperty("spec", spec);
        return resource;
    }
}
