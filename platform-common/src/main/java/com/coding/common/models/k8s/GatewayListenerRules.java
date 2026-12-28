package com.coding.common.models.k8s;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Istio 表单和执行面共用的监听规则。每次检查一组监听时使用独立的端口及域名集合。 */
public final class GatewayListenerRules {
    public static final String HARBOR_HTTPS_LISTENER = "harbor-https";
    public static final String HARBOR_TLS_SECRET = "harbor-tls";
    private static final Set<String> PROTOCOLS = Set.of("HTTP", "HTTPS", "TLS", "TCP", "UDP");
    private static final Pattern DNS_NAME = Pattern.compile(
            "[a-z0-9](?:[-a-z0-9]*[a-z0-9])?(?:\\.[a-z0-9](?:[-a-z0-9]*[a-z0-9])?)*");

    private final Set<String> names = new HashSet<>();
    private final Set<String> endpoints = new HashSet<>();
    private final Map<Integer, String> tcpProtocols = new HashMap<>();

    /** 先检查原始列表，防止按名称合并时把重复项或冒用的保留名覆盖掉。空列表的清理权限由调用方校验。 */
    public static void validate(List<GatewayListenerDTO> listeners, boolean harbor) {
        if (harbor && listeners.size() != 1) {
            throw invalid("Harbor 只能合并一条 HTTPS 监听");
        }
        GatewayListenerRules rules = new GatewayListenerRules();
        for (GatewayListenerDTO item : listeners) {
            if (item == null) {
                throw invalid("Gateway 监听器不能为空");
            }
            item.setProtocol(text(item.getProtocol()).toUpperCase(Locale.ROOT));
            String host = text(item.getHostname()).toLowerCase(Locale.ROOT);
            item.setHostname(host.isEmpty() ? null : host);
            rules.add(item.getName(), item.getPort(), item.getProtocol(), host);
            // TLS 模式和证书校验通过后，才核对 Harbor 能维护的固定监听。
            normalizeTls(item);
            checkOwner(item, harbor);
        }
    }

    /** 逐项核对同一网关上的声明，既用于表单，也用于合并后包含集群存量监听的完整列表。 */
    public void add(String name, Integer port, String protocol, String hostname) {
        if (!dnsName(name) || !names.add(name) || port == null || port < 1 || port > 65535) {
            throw invalid("Gateway 监听器名称重复、名称格式错误或端口不在 1-65535 范围内");
        }
        if (names.size() > 64) {
            throw invalid("Gateway 合并后最多允许 64 条监听");
        }
        if (protocol == null || !PROTOCOLS.contains(protocol)) {
            throw invalid("不支持的 Gateway 监听协议");
        }
        String host = text(hostname).toLowerCase(Locale.ROOT);
        if (!host.isEmpty() && ("TCP".equals(protocol) || "UDP".equals(protocol)
                || host.length() > 253 || !dnsName(host.startsWith("*.") ? host.substring(2) : host))) {
            throw invalid("Gateway 监听域名不合法，TCP 和 UDP 不能设置域名");
        }
        // UDP 单独占用端口。TCP 直通无法按域名分流，TLS 透传和 HTTPS 终止可按不同 SNI 共存。
        String family = "HTTPS".equals(protocol) ? "TLS" : protocol;
        String bound = "UDP".equals(protocol) ? null : tcpProtocols.putIfAbsent(port, family);
        if (bound != null && !bound.equals(family) || !endpoints.add(family + "|" + port + "|" + host)) {
            throw invalid("Gateway 端口 " + port + " 的监听协议或域名冲突，请检查实际目标端口和已有监听");
        }
    }

    /** 平台 Gateway 中只有 Harbor 可以按保留名更新自己的域名，不能借合并修改 Istio 监听。 */
    private static void checkOwner(GatewayListenerDTO item, boolean harbor) {
        if (harbor != HARBOR_HTTPS_LISTENER.equals(item.getName())) {
            throw invalid("harbor-https 是 Harbor 专用的监听名称，不能与 Istio 端口表混用");
        }
        if (harbor && (item.getPort() != 443 || !"HTTPS".equals(item.getProtocol())
                || item.getHostname() == null || item.getHostname().startsWith("*.")
                || !HARBOR_TLS_SECRET.equals(item.getTlsSecret()))) {
            throw invalid("Harbor 监听必须使用具体域名、HTTPS 443 和 harbor-tls 证书");
        }
    }

    /** 清掉非 TLS 监听和透传监听遗留的证书引用，只有终止 TLS 才校验证书名称。 */
    private static void normalizeTls(GatewayListenerDTO item) {
        boolean https = "HTTPS".equals(item.getProtocol());
        if (!https && !"TLS".equals(item.getProtocol())) {
            item.setTlsMode(null);
            item.setTlsSecret(null);
            return;
        }
        String mode = text(item.getTlsMode());
        if (mode.isEmpty()) {
            mode = https ? "Terminate" : "Passthrough";
        }
        if (!"Terminate".equals(mode) && !"Passthrough".equals(mode)) {
            throw invalid("不支持的 TLS 模式");
        }
        if (https && "Passthrough".equals(mode)) {
            throw invalid("HTTPS listener 只能是 Terminate");
        }
        String secret = "Terminate".equals(mode) ? text(item.getTlsSecret()) : null;
        if (secret != null && !dnsName(secret)) {
            throw invalid("TLS Terminate 必须指定有效的证书 Secret 名称");
        }
        item.setTlsMode(mode);
        item.setTlsSecret(secret);
    }

    private static boolean dnsName(String value) {
        return value != null && value.length() <= 253 && DNS_NAME.matcher(value).matches();
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
