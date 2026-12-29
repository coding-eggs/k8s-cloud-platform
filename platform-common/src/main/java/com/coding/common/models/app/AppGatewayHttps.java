package com.coding.common.models.app;

import com.coding.common.exception.BusinessValidationException;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Locale;
import java.util.regex.Pattern;

/** 应用网关 HTTPS 的名称和路由约束，供配置保存、监听同步与渲染共用。 */
public final class AppGatewayHttps {
    /** 每个集群的入口只维护一份平台证书，应用配置和发布快照不接受覆盖。 */
    public static final String HOSTNAME = "ackcp.cloud";
    public static final String SECRET_NAMESPACE = "istio-system";
    public static final String SECRET_NAME = "ackcp-cloud-tls";

    private static final Pattern PREFIX = Pattern.compile("/[a-zA-Z0-9._~/-]*");

    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern IPV4 = Pattern.compile("[0-9]+(?:\\.[0-9]+){3}");
    public static final Settings DEFAULTS = new Settings(HOSTNAME, SECRET_NAME);

    /**
     * 非敏感配置，由 Istio 组件维护。Secret 仅允许在 istio-system 中引用。
     *
     * @param hostname 应用网关的 HTTPS 主机名
     * @param secretName Secret 名称
     */
    @Schema(description = "应用网关的 HTTPS 主机名设置")
    public record Settings(
            @Schema(description = "应用网关的 HTTPS 主机名") String hostname,
            @Schema(description = "Secret 名称") String secretName) {
        /**
         * 去除主机名和 Secret 名称的首尾空格。主机名先转小写，Secret 名称必须已经符合小写 DNS 命名规则。
         *
         * @param hostname HTTPS 监听使用的具体域名，不含协议、端口或路径
         * @param secretName 位于 {@code istio-system} 的 TLS Secret 名称，不带命名空间前缀
         * @throws IllegalArgumentException 主机名不是具体域名，或 Secret 名称不符合 DNS 命名规则
         */
        public Settings {
            hostname = hostname == null ? "" : hostname.trim().toLowerCase(Locale.ROOT);
            secretName = secretName == null ? "" : secretName.trim();
            if (!dnsName(hostname) || IPV4.matcher(hostname).matches()) {
                throw new IllegalArgumentException("应用网关 HTTPS 需要具体域名，不能包含 IP、通配符、协议、路径或端口");
            }
            if (!dnsName(secretName)) {
                throw new IllegalArgumentException("请填写 istio-system 下的 TLS Secret 名称，不带命名空间前缀");
            }
        }
    }

    private static boolean dnsName(String value) {
        if (value.isBlank() || value.length() > 253) {
            return false;
        }
        for (String label : value.split("\\.", -1)) {
            if (!DNS_LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    private AppGatewayHttps() {
    }

    /** 独立于明文监听，防止切换协议时旧 HTTPRoute 绑定到另一种协议。 */
    public static String sectionName(int port) {
        return "p" + port + "-https";
    }

    /** HTTPRoute 的 PathPrefix 按路径段匹配。根路径等同默认路由，省略以保持快照一致。 */
    public static String pathPrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String prefix = raw.trim();
        if (prefix.length() > 512 || !PREFIX.matcher(prefix).matches() || prefix.contains("//")
                || (prefix + "/").contains("/./") || (prefix + "/").contains("/../")) {
            throw new BusinessValidationException("网关 HTTPS 路径前缀须以 / 开头，最长 512 个字符，仅支持字母、数字和 . _ ~ - /，不能包含 //、. 或 .. 路径段");
        }
        if ("/".equals(prefix)) {
            return null;
        }
        return prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    }
}
