package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.IngressListenerDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetRequestDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 应用端口池的命名空间 ListenerSet（Gateway API v1）。
 *
 * <p>2026-11-08 真集群实测（spec §0）：ListenerSet 挂到入口 Gateway 后，每个 listener 由 Envoy 实际监听；
 * listener 的 {@code allowedRoutes.from: Same} 让别的命名空间的路由挂不上来。
 * 名称 / 端口 / 协议都由 platform-api 按分配表算好，这里只做格式校验与组装。
 */
public final class IngressListenerSetObjects {

    public static final CustomResourceDefinitionContext CRD =
            new CustomResourceDefinitionContext.Builder()
                    .withGroup("gateway.networking.k8s.io")
                    .withVersion("v1")
                    .withKind("ListenerSet")
                    .withPlural("listenersets")
                    .withScope("Namespaced")
                    .build();

    public static final String CRD_NAME = "listenersets.gateway.networking.k8s.io";

    private static final Set<String> PROTOCOLS = Set.of("HTTP", "HTTPS", "TCP");
    private static final String PLATFORM_LISTENER_SET = "platform-ingress";
    private static final String GATEWAY_NAMESPACE = "istio-system";
    private static final String GATEWAY_NAME = "external-gateway";
    private static List<Map<String, String>> certificateRefs(AppGatewayHttps.Settings settings) {
        return List.of(Map.of("group", "", "kind", "Secret", "namespace", AppGatewayHttps.SECRET_NAMESPACE,
                "name", settings.secretName()));
    }

    /** Gateway API：一个 ListenerSet 最多 64 个 listener */
    static final int MAX_LISTENERS = 64;

    private IngressListenerSetObjects() {
    }

    /** 校验入口监听器配置。 */
    public static void validate(IngressListenerSetRequestDTO req) {
        if (req == null || isBlank(req.getNamespace()) || isBlank(req.getName())
                || isBlank(req.getParentName()) || isBlank(req.getParentNamespace())) {
            throw bad("ListenerSet 参数不完整");
        }
        List<IngressListenerDTO> listeners = req.getListeners() == null ? List.of() : req.getListeners();
        if (listeners.size() > MAX_LISTENERS) {
            throw bad("一个 ListenerSet 最多 " + MAX_LISTENERS + " 个 listener，实际 " + listeners.size());
        }
        Set<String> names = new HashSet<>();
        Set<Integer> ports = new HashSet<>();
        for (IngressListenerDTO l : listeners) {
            if (l == null || isBlank(l.getName())) {
                throw bad("listener 名称不能为空");
            }
            if (!names.add(l.getName())) {
                throw bad("listener 名称重复：" + l.getName());
            }
            if (l.getPort() == null || l.getPort() < 1 || l.getPort() > 65535) {
                throw bad("listener 端口不合法：" + l.getName() + "=" + l.getPort());
            }
            if (!ports.add(l.getPort())) {
                throw bad("listener 端口重复：" + l.getPort());
            }
            String protocol = l.getProtocol() == null ? "" : l.getProtocol().trim().toUpperCase(Locale.ROOT);
            if (!PROTOCOLS.contains(protocol)) {
                throw bad("端口池 listener 只支持 HTTP / HTTPS / TCP：" + l.getProtocol());
            }
            if ("HTTPS".equals(protocol)) {
                validateHttps(req, l);
            }
            l.setProtocol(protocol);
        }
    }

    /** 识别平台管理的入口。 */
    public static boolean isPlatformIngress(IngressListenerSetRequestDTO req) {
        return PLATFORM_LISTENER_SET.equals(req.getName()) && GATEWAY_NAMESPACE.equals(req.getParentNamespace())
                && GATEWAY_NAME.equals(req.getParentName());
    }

    private static void validateHttps(IngressListenerSetRequestDTO req, IngressListenerDTO listener) {
        if (!isPlatformIngress(req)) {
            throw bad("HTTPS 仅允许在 platform-ingress 上绑定 istio-system/external-gateway");
        }
        String expected = AppGatewayHttps.sectionName(listener.getPort());
        if (!expected.equals(listener.getName())) {
            throw bad("HTTPS 监听名称应为 " + expected + "，不能复用明文路由的 sectionName");
        }
    }

    /** 构建入口监听器集合。 */
    public static GenericKubernetesResource build(IngressListenerSetRequestDTO req) {
        return build(req, AppGatewayHttps.DEFAULTS);
    }

    /** 构建入口监听器集合。 */
    public static GenericKubernetesResource build(IngressListenerSetRequestDTO req, AppGatewayHttps.Settings settings) {
        List<Map<String, Object>> specs = new ArrayList<>();
        for (IngressListenerDTO l : req.getListeners()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", l.getName());
            m.put("port", l.getPort());
            String protocol = l.getProtocol().toUpperCase(Locale.ROOT);
            m.put("protocol", protocol);
            if ("HTTPS".equals(protocol)) {
                validateHttps(req, l);
                m.put("hostname", settings.hostname());
                // 始终明确指定平台 Secret 的命名空间，避免误用租户空间中的同名证书。
                m.put("tls", Map.of("mode", "Terminate", "certificateRefs", certificateRefs(settings)));
            }
            m.put("allowedRoutes", Map.of("namespaces", Map.of("from", "Same")));
            specs.add(m);
        }
        Map<String, Object> parentRef = new LinkedHashMap<>();
        parentRef.put("group", "gateway.networking.k8s.io");
        parentRef.put("kind", "Gateway");
        parentRef.put("name", req.getParentName());
        parentRef.put("namespace", req.getParentNamespace());
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("parentRef", parentRef);
        spec.put("listeners", specs);

        GenericKubernetesResource r = new GenericKubernetesResource();
        r.setApiVersion("gateway.networking.k8s.io/v1");
        r.setKind("ListenerSet");
        r.setMetadata(new ObjectMetaBuilder()
                .withName(req.getName())
                .withNamespace(req.getNamespace())
                .addToLabels("platform.coding/managed", "true")
                .build());
        r.setAdditionalProperty("spec", spec);
        return r;
    }

    /** 从现网对象读状态：spec 给端口与协议，status.listeners[].conditions 给是否生效 / 冲突 */
    public static IngressListenerSetStatusDTO status(GenericKubernetesResource r) {
        return status(r, AppGatewayHttps.DEFAULTS);
    }

    /** 从监听器状态条件提取入口可用性与失败信息。 */
    @SuppressWarnings("unchecked")
    public static IngressListenerSetStatusDTO status(GenericKubernetesResource r, AppGatewayHttps.Settings settings) {
        IngressListenerSetStatusDTO out = new IngressListenerSetStatusDTO();
        if (r == null) {
            return out;
        }
        out.setExists(true);
        Long generation = r.getMetadata() == null ? null : r.getMetadata().getGeneration();
        Map<?, ?> status = r.getAdditionalProperties().get("status") instanceof Map<?, ?> st ? st : Map.of();
        // 先排除明确属于其他版本的条件，再按固定优先级选出集合级失败原因。
        Map<?, ?> setFailure = failure(currentConditions(status.get("conditions"), generation));
        // Istio 会把父 Gateway 的地址告警投影到整个集合。仅此时按各监听自身的状态判断。
        if (setFailure != null && "Programmed".equals(setFailure.get("type"))
                && "False".equals(setFailure.get("status")) && "AddressNotUsable".equals(setFailure.get("reason"))) {
            setFailure = null;
        }
        Map<String, Map<String, Object>> statusByName = new LinkedHashMap<>();
        // 状态按名称关联，同名条目沿用最后一次上报。
        List<?> reported = status.get("listeners") instanceof List<?> entries ? entries : List.of();
        for (Object o : reported) {
            if (o instanceof Map<?, ?> m) {
                statusByName.put(String.valueOf(m.get("name")), (Map<String, Object>) m);
            }
        }
        if (!(r.getAdditionalProperties().get("spec") instanceof Map<?, ?> spec)
                || !(spec.get("listeners") instanceof List<?> ls)) {
            return out;
        }
        boolean platformGateway = r.getMetadata() != null && PLATFORM_LISTENER_SET.equals(r.getMetadata().getName())
                && spec.get("parentRef") instanceof Map<?, ?> parent
                && GATEWAY_NAMESPACE.equals(parent.get("namespace")) && GATEWAY_NAME.equals(parent.get("name"))
                && "gateway.networking.k8s.io".equals(parent.get("group")) && "Gateway".equals(parent.get("kind"));
        for (Object o : ls) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            IngressListenerSetStatusDTO.Listener l = new IngressListenerSetStatusDTO.Listener();
            l.setName(String.valueOf(m.get("name")));
            l.setPort(m.get("port") instanceof Number n ? n.intValue() : null);
            l.setProtocol(m.get("protocol") == null ? null : String.valueOf(m.get("protocol")));
            boolean https = "HTTPS".equals(l.getProtocol());
            if (https) {
                l.setHostname(m.get("hostname") instanceof String host ? host : null);
            }
            // 只有网关、主机名、TLS 终止方式和证书引用均匹配，才认作当前配置的监听器。
            if (https && platformGateway && settings.hostname().equals(l.getHostname())
                    && m.get("tls") instanceof Map<?, ?> tls && "Terminate".equals(tls.get("mode"))
                    && certificateRefs(settings).equals(tls.get("certificateRefs"))) {
                l.setTlsSecret(settings.secretName());
            }
            Map<String, Object> st = statusByName.getOrDefault(l.getName(), Map.of());
            // 监听器自身的失败原因优先，缺少自身失败原因时才采用集合级结果。
            applyConditions(l, currentConditions(st.get("conditions"), generation), setFailure);
            out.getListeners().add(l);
        }
        return out;
    }

    private static Map<String, Map<?, ?>> currentConditions(Object conditions, Long generation) {
        if (!(conditions instanceof List<?> conds)) {
            return Map.of();
        }
        // 换证书后，控制器可能尚未更新同名监听的状态。丢弃明确属于旧版本的条件。
        Map<String, Map<?, ?>> current = new LinkedHashMap<>();
        for (Object c : conds) {
            if (!(c instanceof Map<?, ?> cm) || !(cm.get("type") instanceof String type)) {
                continue;
            }
            if (generation != null && cm.get("observedGeneration") instanceof Number seen
                    && seen.longValue() != generation) {
                continue;
            }
            current.put(type, cm);
        }
        return current;
    }

    private static Map<?, ?> failure(Map<String, Map<?, ?>> current) {
        // Programmed=True 也可能同时存在 ResolvedRefs=False。按固定优先级报告原因，不依赖数组顺序。
        for (String type : List.of("Conflicted", "ResolvedRefs", "Accepted", "Programmed")) {
            Map<?, ?> condition = current.get(type);
            if (condition == null) {
                continue;
            }
            String expected = "Conflicted".equals(type) ? "False" : "True";
            if (!expected.equals(condition.get("status"))) {
                return condition;
            }
        }
        return null;
    }

    /** 将集群返回的条件合并到监听器状态。 */
    private static void applyConditions(IngressListenerSetStatusDTO.Listener l,
                                        Map<String, Map<?, ?>> current, Map<?, ?> setFailure) {
        // 优先展示监听自身原因。父 Gateway 拒绝整个 ListenerSet 时也不能显示已生效。
        Map<?, ?> condition = failure(current);
        if (condition == null) {
            condition = setFailure;
        }
        if (condition != null) {
            String type = String.valueOf(condition.get("type"));
            l.setConflicted("Conflicted".equals(type) && "True".equals(condition.get("status")));
            l.setReason(condition.get("reason") instanceof String reason ? reason : type);
            l.setMessage(condition.get("message") instanceof String message ? message : null);
            return;
        }
        if ("HTTPS".equals(l.getProtocol())) {
            if (l.getTlsSecret() == null) {
                l.setReason("InvalidCertificateRef");
                l.setMessage("HTTPS 监听与平台网关、域名或证书配置不一致，请重新发布");
                return;
            }
            if (!current.containsKey("ResolvedRefs")) {
                l.setReason("Pending");
                l.setMessage("等待网关确认 HTTPS 证书引用");
                return;
            }
        }
        l.setProgrammed(current.containsKey("Programmed"));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static CloudPlatformException bad(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
