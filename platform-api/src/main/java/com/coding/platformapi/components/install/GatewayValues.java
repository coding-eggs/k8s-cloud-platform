package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.platformapi.components.IngressPortPool;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 转换 Istio 的 Service 端口与 Gateway 监听，隔离平台字段和 Helm 参数。 */
public final class GatewayValues {

    /** 各命名空间 ListenerSet 挂到 external-gateway 的准入标签（与 IngressListenerSync 打的标签一致） */
    public static final Map<String, String> INGRESS_LISTENER_LABELS = Map.of("ingress.platform.coding/ports", "true");

    private GatewayValues() {
    }

    /** 展开应用端口池，再过滤仅网关控制器使用的监听与证书字段。 */
    public static Map<String, Object> forHelm(Map<String, Object> values) {
        // 先生成应用所在的 Service 端口，同时移除平台的端口池配置。
        return withoutGatewayListenerFields(IngressPortPool.render(values));
    }

    /**
     * 从端口表派生 Gateway listener：
     * <ul>
     *   <li>端口 = {@code targetPort}（Envoy 实际监听端口；Service 的 port 只是对外映射）；</li>
     *   <li>{@code listener} 为空 = 仅 Service（如 15021 status-port），不生成 listener；</li>
     *   <li>协议为表单里选的 HTTP / HTTPS / TLS / TCP / UDP；HTTPS 必须带证书 Secret。</li>
     * </ul>
     */
    static List<GatewayListenerDTO> externalGatewayListeners(List<ReleaseSpec> releases) {
        ReleaseSpec gateway = releases.stream()
                .filter(r -> "external-gateway".equals(r.releaseName()))
                .findFirst().orElse(null);
        if (gateway == null) {
            return List.of();
        }
        Object service = gateway.contractValues().get("service");
        if (!(service instanceof Map<?, ?> svc) || !(svc.get("ports") instanceof List<?> rows)) {
            return List.of();
        }
        List<GatewayListenerDTO> out = new ArrayList<>();
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> row)) {
                continue;
            }
            Object listener = row.get("listener");
            String protocol = listener == null ? "" : listener.toString().trim().toUpperCase(Locale.ROOT);
            if (protocol.isEmpty()) {
                continue;
            }
            // 网关监听 Service 转发到的目标端口，未指定 targetPort 时才使用 port。
            Object port = row.get("targetPort") != null ? row.get("targetPort") : row.get("port");
            if (!(port instanceof Number n) || n.intValue() < 1 || n.intValue() > 65535) {
                continue;
            }
            GatewayListenerDTO dto = new GatewayListenerDTO();
            Object name = row.get("name");
            dto.setName(name == null || name.toString().isBlank() ? "port-" + n.intValue() : name.toString());
            dto.setPort(n.intValue());
            dto.setProtocol(protocol);
            // 未指定模式时，HTTPS 默认终止 TLS，TLS 默认透传。透传时无需引用证书。
            boolean tlsProtocol = "HTTPS".equals(protocol) || "TLS".equals(protocol);
            Object mode = row.get("tlsMode");
            String tlsMode = mode == null || mode.toString().isBlank()
                    ? ("HTTPS".equals(protocol) ? "Terminate" : "Passthrough")
                    : mode.toString();
            dto.setTlsMode(tlsProtocol ? tlsMode : null);
            Object secret = row.get("tlsSecret");
            dto.setTlsSecret(tlsProtocol && !"Passthrough".equals(tlsMode) && secret != null
                    ? secret.toString() : null);
            out.add(dto);
        }
        return out;
    }

    /** 端口池启用时 Gateway 才放行 ListenerSet；停用 = null（k8s-server 去掉 allowedListeners） */
    static Map<String, String> allowedListenerLabels(List<ReleaseSpec> releases) {
        return releases.stream()
                .filter(r -> "external-gateway".equals(r.releaseName()))
                .findFirst()
                .map(r -> IngressPortPool.fromValues(r.contractValues()) != null ? INGRESS_LISTENER_LABELS : null)
                .orElse(null);
    }

    /** 提取网关中可用于端口占用检查的映射，跳过历史数据中的非对象行。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> portRows(ReleaseSpec gateway) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!(gateway.contractValues().get("service") instanceof Map<?, ?> service)
                || !(service.get("ports") instanceof List<?> list)) {
            return rows;
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                rows.add((Map<String, Object>) m);
            }
        }
        return rows;
    }

    /** 把端口行裁成 Helm 的 Service 端口字段（listener/tlsSecret 只给平台用） */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> withoutGatewayListenerFields(Map<String, Object> values) {
        if (!(values.get("service") instanceof Map<?, ?> service)
                || !(service.get("ports") instanceof List<?> ports)) {
            return values;
        }
        List<Map<String, Object>> cleaned = new ArrayList<>();
        for (Object o : ports) {
            if (!(o instanceof Map<?, ?> row)) {
                continue;
            }
            // 只向 Service 传递支持的端口字段，Gateway 监听仍保留在原快照。
            cleaned.add(servicePort(row));
        }
        Map<String, Object> svc = new LinkedHashMap<>((Map<String, Object>) service);
        svc.put("ports", cleaned);
        Map<String, Object> out = new LinkedHashMap<>(values);
        out.put("service", svc);
        return out;
    }

    /** 只复制 Kubernetes Service 端口字段，忽略空值。 */
    private static Map<String, Object> servicePort(Map<?, ?> row) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (String key : List.of("name", "port", "targetPort", "protocol", "nodePort")) {
            if (row.get(key) != null) {
                copy.put(key, row.get(key));
            }
        }
        return copy;
    }

    /**
     * 存量快照的端口行没有 {@code listener}（功能上线前装的）。重放时按 recipe 默认行（同名/同端口）补齐；
     * 默认行也没有时按端口兜底：80→HTTP、443→TLS，其余保持「仅 Service」。
     *
     * <p>不补的话重放会得到「没有 listener」→ 不生成 Gateway CR，用户会以为功能没生效。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withGatewayListenerDefaults(Map<String, Object> values,
                                                           Map<String, Object> defaults) {
        if (!(values.get("service") instanceof Map<?, ?> service)
                || !(service.get("ports") instanceof List<?> rows)) {
            return values;
        }
        List<Map<String, Object>> defaultRows = List.of();
        if (defaults.get("service") instanceof Map<?, ?> defaultService
                && defaultService.get("ports") instanceof List<?> list) {
            defaultRows = (List<Map<String, Object>>) list;
        }
        List<Map<String, Object>> enriched = new ArrayList<>();
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> raw)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) raw);
            if (row.get("listener") == null) {
                // 旧端口行缺少监听器配置时，先按名称匹配配方默认行，找不到再按端口匹配。
                fillListener(row, defaultRowFor(defaultRows, row));
            }
            enriched.add(row);
        }
        Map<String, Object> svc = new LinkedHashMap<>((Map<String, Object>) service);
        svc.put("ports", enriched);
        Map<String, Object> out = new LinkedHashMap<>(values);
        out.put("service", svc);
        return out;
    }

    /** 优先使用配方的监听和证书引用，缺少默认行时只为 80 和 443 推断协议。 */
    private static void fillListener(Map<String, Object> row, Map<String, Object> fallback) {
        if (fallback != null && fallback.get("listener") != null) {
            row.put("listener", fallback.get("listener"));
            if (fallback.get("tlsMode") != null) {
                row.put("tlsMode", fallback.get("tlsMode"));
            }
            if (fallback.get("tlsSecret") != null) {
                row.put("tlsSecret", fallback.get("tlsSecret"));
            }
        } else {
            Object port = row.get("port");
            int value = port instanceof Number n ? n.intValue() : -1;
            String listener = value == 80 ? "HTTP" : value == 443 ? "TLS" : "";
            row.put("listener", listener);
            if ("TLS".equals(listener)) {
                row.put("tlsMode", "Passthrough");
            }
        }
    }

    /** 名称匹配优先于端口匹配，避免用户修改映射端口时丢失协议。 */
    private static Map<String, Object> defaultRowFor(List<Map<String, Object>> defaults,
                                                     Map<String, Object> row) {
        Object name = row.get("name");
        for (Map<String, Object> d : defaults) {
            if (name != null && name.equals(d.get("name"))) {
                return d;
            }
        }
        Object port = row.get("port");
        for (Map<String, Object> d : defaults) {
            if (port != null && port.equals(d.get("port"))) {
                return d;
            }
        }
        return null;
    }
}
