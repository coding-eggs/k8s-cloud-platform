package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.GatewayListenerRules;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.common.models.k8s.GatewayListenerRules.HARBOR_HTTPS_LISTENER;
import static com.coding.common.models.k8s.GatewayListenerRules.HARBOR_TLS_SECRET;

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

    public static final String NAMESPACE = "istio-system";
    public static final String NAME = "external-gateway";


    private ExternalGatewayObjects() {
    }

    /**
     * 组装外部网关所需的资源。
     *
     * @param namespace Gateway 所在的命名空间
     * @param name Gateway 资源名称
     * @param serviceName 网关关联的 Service 名称
     * @param listeners 要写入 Gateway 的监听器配置
     */
    public static GenericKubernetesResource build(String namespace, String name, String serviceName,
                                                  List<GatewayListenerDTO> listeners) {
        // 先把监听表单转成网关规格，未指定模式的 HTTPS 监听默认终止 TLS，TLS 监听默认透传。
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
     * <p>Harbor 更新时仅提供自己的 HTTPS 监听，其余监听从已有网关中保留。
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

    /** 覆盖时保留 Harbor，合并时保留其他所有监听。合并空表只清理已确认归属的 Harbor 监听。 */
    public static List<Map<String, Object>> reconcileListeners(GenericKubernetesResource existing,
                                                               List<Map<String, Object>> incoming, boolean merge) {
        boolean removeHarbor = merge && incoming.isEmpty();
        List<Map<String, Object>> keep = new ArrayList<>();
        for (Map<String, Object> listener : listenersOf(existing)) {
            // 旧对象碰巧同名但证书或端口不同，不能将它当作平台的 Harbor 监听接管或删除。
            boolean harbor = isHarbor(listener);
            if (!merge && !harbor) {
                continue;
            }
            if (removeHarbor && harbor) {
                continue;
            }
            keep.add(listener);
        }
        List<Map<String, Object>> result = mergeByName(keep, incoming);
        // 两方各自合法仍可能争用同一端口，必须在合并后再检查一次。
        GatewayListenerRules rules = new GatewayListenerRules();
        for (Map<String, Object> item : result) {
            Integer port = item.get("port") instanceof Number number ? number.intValue() : null;
            rules.add((String) item.get("name"), port, (String) item.get("protocol"), (String) item.get("hostname"));
        }
        return result;
    }

    /** 从已有网关读取完整监听，保留声明中未建模的路由和 TLS 属性。 */
    public static List<Map<String, Object>> listenersOf(GenericKubernetesResource existing) {
        if (existing == null) {
            return List.of();
        }
        if (!(existing.getAdditionalProperties().get("spec") instanceof Map<?, ?> spec)
                || !(spec.get("listeners") instanceof List<?> current) || current.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无法确认已有 Gateway 的监听配置");
        }
        List<Map<String, Object>> listeners = new ArrayList<>();
        for (Object item : current) {
            if (!(item instanceof Map<?, ?> listener) || !(listener.get("name") instanceof String)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "已有 Gateway 存在无效的监听配置");
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            listener.forEach((key, value) -> copy.put(String.valueOf(key), value));
            listeners.add(copy);
        }
        return listeners;
    }

    /** 只有固定 HTTPS 入口及其同命名空间专用证书才能确认是既有 Harbor 监听。 */
    public static boolean isHarbor(Map<String, Object> listener) {
        if (!HARBOR_HTTPS_LISTENER.equals(listener.get("name"))) {
            return false;
        }
        if (!"HTTPS".equals(listener.get("protocol")) || !(listener.get("port") instanceof Number port)
                || port.intValue() != 443 || !(listener.get("hostname") instanceof String host) || host.isBlank()
                || !(listener.get("tls") instanceof Map<?, ?> tls) || !"Terminate".equals(tls.get("mode"))
                || !(tls.get("certificateRefs") instanceof List<?> refs) || refs.size() != 1
                || !(refs.getFirst() instanceof Map<?, ?> ref) || !harborCertificate(ref)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "现有 harbor-https 监听与 Harbor 入口不符，请先核对归属");
        }
        return true;
    }

    private static boolean harborCertificate(Map<?, ?> ref) {
        return HARBOR_TLS_SECRET.equals(ref.get("name"))
                && (ref.get("kind") == null || "Secret".equals(ref.get("kind")))
                && (ref.get("group") == null || "".equals(ref.get("group")))
                && (ref.get("namespace") == null || NAMESPACE.equals(ref.get("namespace")));
    }

    /** 保留表单派生的监听属性。直接构造资源时沿用 HTTPS 终止、TLS 透传的默认模式。 */
    private static Map<String, Object> listenerSpec(GatewayListenerDTO listener) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("name", listener.getName());
        spec.put("port", listener.getPort());
        spec.put("protocol", listener.getProtocol());
        spec.put("allowedRoutes", Map.of("namespaces", Map.of("from", "All")));
        if (listener.getHostname() != null && !listener.getHostname().isBlank()) {
            spec.put("hostname", listener.getHostname().trim());
        }
        boolean https = "HTTPS".equals(listener.getProtocol());
        if (!https && !"TLS".equals(listener.getProtocol())) {
            return spec;
        }
        String mode = listener.getTlsMode();
        if (mode == null || mode.isBlank()) {
            mode = https ? "Terminate" : "Passthrough";
        }
        if ("Passthrough".equals(mode)) {
            spec.put("tls", Map.of("mode", "Passthrough"));
        } else {
            // 证书引用固定在网关命名空间，透传监听不能携带 certificateRefs。
            spec.put("tls", Map.of("mode", "Terminate", "certificateRefs",
                    List.of(Map.of("group", "", "kind", "Secret", "name", listener.getTlsSecret()))));
        }
        return spec;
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
     * 根据已转换的监听器规格构造外部 Gateway。
     *
     * @param namespace Gateway 所在的命名空间
     * @param name Gateway 资源名称
     * @param serviceName 用于拼装网关集群内主机名的 Service 名称
     * @param specs 已转换为 Gateway 规范的监听器列表
     * @param allowedListenerLabels 允许挂接 ListenerSet 的命名空间必须匹配的标签，未指定时省略 {@code spec.allowedListeners}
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
