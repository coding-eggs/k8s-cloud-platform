package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.GatewayListenerRules;
import com.coding.platformapi.components.DeepMerge;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.models.HarborInstallRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Harbor 的访问地址、Chart 参数和快照转换。外部口令只通过 Secret 引用。 */
public final class HarborValues {

    /** Harbor 的 HTTPS 证书 Secret（route 模式必须放 istio-system：Gateway 的 certificateRefs 只能同命名空间） */
    static final String HARBOR_TLS_SECRET = GatewayListenerRules.HARBOR_TLS_SECRET;
    /** Harbor 在 443 上的 listener 名（HTTPRoute 用 sectionName 绑它，避免挂到别的 HTTP listener 上） */
    static final String HARBOR_HTTPS_LISTENER = GatewayListenerRules.HARBOR_HTTPS_LISTENER;
    /** 外部数据库 / Redis 的口令 Secret（键：password / REDIS_PASSWORD[+REDIS_USERNAME]） */
    static final String HARBOR_EXTERNAL_DB_SECRET = "platform-harbor-external-db";
    static final String HARBOR_EXTERNAL_REDIS_SECRET = "platform-harbor-external-redis";

    private HarborValues() {
    }

    /** 只持久化重放所需的已知字段，排除口令、证书与私钥。 */
    static void writeSnapshot(HarborInstallRequest harbor, Map<String, Object> platform) {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("exposeMode", harbor.getExposeMode());
        h.put("host", harbor.getHost() == null ? "" : harbor.getHost());
        h.put("nodePort", harbor.getNodePort());
        h.put("port", harbor.getPort());
        // 平台调 Harbor API / 凭据 endpoint 用的完整 authority（nodePort/LB 要带端口）
        h.put("externalHost", harborAuthority(harbor));
        h.put("databaseMode", harbor.getDatabaseMode());
        h.put("dbHost", harbor.getDbHost());
        h.put("dbPort", harbor.getDbPort());
        h.put("dbUsername", harbor.getDbUsername());
        h.put("dbName", harbor.getDbName());
        h.put("dbSslMode", harbor.getDbSslMode());
        h.put("redisMode", harbor.getRedisMode());
        h.put("redisAddr", harbor.getRedisAddr());
        h.put("redisUsername", harbor.getRedisUsername());
        h.put("migrationPaused", Boolean.TRUE.equals(harbor.getMigrationPaused()));
        // HTTPS 开关要记：编辑表单回填用。证书/私钥**不记**（只在本次请求里流动）
        h.put("https", Boolean.TRUE.equals(harbor.getHttps()));
        h.put("httpsPort", harbor.getHttpsPort());
        h.put("httpsNodePort", harbor.getHttpsNodePort());
        // 出网代理也要记：不记的话下一次「没改动」的重放会把代理丢掉，复制立刻断
        h.put("httpProxy", harbor.getHttpProxy());
        h.put("httpsProxy", harbor.getHttpsProxy());
        h.put("noProxy", harbor.getNoProxy());
        platform.put("harbor", h);
    }

    /**
     * 平台访问 Harbor 的完整 authority（host[:port]）：
     * route 用域名；loadBalancer / nodePort 的 80、443 是默认端口，不写进 authority
     * （NodePort 也可以把 443/80 当 nodePort 用 —— 例如 gateway 让出 443 后让 Harbor 自己占 443）。
     */
    static String harborAuthority(HarborInstallRequest harbor) {
        String host = harbor.getHost();
        boolean https = Boolean.TRUE.equals(harbor.getHttps());
        if ("nodePort".equals(harbor.getExposeMode())) {
            Integer nodePort = https ? harbor.getHttpsNodePort() : harbor.getNodePort();
            if (nodePort == null) {
                return host;
            }
            return (https && nodePort == 443) || (!https && nodePort == 80)
                    ? host : host + ":" + nodePort;
        }
        if ("loadBalancer".equals(harbor.getExposeMode())) {
            Integer port = https ? harbor.getHttpsPort() : harbor.getPort();
            // 80/443 是默认端口，不写进 authority
            return port == null || port == 80 || port == 443 ? host : host + ":" + port;
        }
        return host;
    }

    /**
     * Harbor 的出网代理（core / jobservice / trivy 用）。
     *
     * <p>复制与扫描都是 Harbor 在集群里发起的：节点够不到上游（典型是 docker.io）时，
     * 不给它代理就只会得到「registry is unhealthy」。noProxy 留空时补一份「集群内 + 内网」，
     * 否则 Harbor 连自己的 DB/Redis/PG 也会走代理。
     */
    public static Map<String, Object> harborProxyValues(HarborInstallRequest h) {
        String httpProxy = trimToNull(h.getHttpProxy());
        String httpsProxy = trimToNull(h.getHttpsProxy());
        if (httpProxy == null && httpsProxy == null) {
            return Map.of();
        }
        Map<String, Object> proxy = new LinkedHashMap<>();
        if (httpProxy != null) {
            proxy.put("httpProxy", httpProxy);
        }
        // 表单承诺「HTTPS 代理留空 = 与上面同一个地址」：Go 的 https 请求不会自动回退到 HTTP_PROXY，
        // 不在这里补的话，只填一个代理地址时复制/扫描仍然连不上上游（docker.io 等）
        if (httpsProxy == null) {
            httpsProxy = httpProxy;
        }
        if (httpsProxy != null) {
            proxy.put("httpsProxy", httpsProxy);
        }
        String noProxy = trimToNull(h.getNoProxy());
        if (noProxy == null) {
            noProxy = "127.0.0.1,localhost,.local,.internal,.svc,.cluster.local,"
                    + h.getHost() + ",192.168.0.0/16,10.0.0.0/8,172.16.0.0/12";
        }
        proxy.put("noProxy", noProxy);
        return proxy;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Harbor 的 {@code expose} 段：三种暴露方式**只写选中的那一段**。
     *
     * <p>早先三种都写进 values，走 route（istio）时快照里仍带着 {@code expose.nodePort.ports.https.nodePort}，
     * 看 values 的人会以为还要开 NodePort。chart 只按 {@code expose.type} 渲染，所以那是纯噪声。
     */
    public static Map<String, Object> harborExposeValues(HarborInstallRequest h) {
        boolean https = Boolean.TRUE.equals(h.getHttps());
        boolean viaGateway = https && "route".equals(h.getExposeMode());
        Map<String, Object> expose = new LinkedHashMap<>();
        expose.put("type", h.getExposeMode());
        if (viaGateway) {
            // TLS 在网关终止：Harbor 自己仍是 HTTP
            expose.put("tls", Map.of("enabled", false));
        } else if (https) {
            // 直连模式由 Harbor 终止 TLS，证书从专用 Secret 读取。
            expose.put("tls", Map.of("enabled", true, "certSource", "secret",
                    "secret", Map.of("secretName", HARBOR_TLS_SECRET)));
        } else {
            expose.put("tls", Map.of("enabled", false));
        }
        String mode = h.getExposeMode();
        if ("route".equals(mode)) {
            // HTTPS 时把 HTTPRoute 绑到 443 的那条 listener（不写 sectionName 会挂到所有 HTTP listener 上）
            Map<String, Object> parent = new LinkedHashMap<>();
            parent.put("name", "external-gateway");
            parent.put("namespace", "istio-system");
            if (https) {
                parent.put("sectionName", HARBOR_HTTPS_LISTENER);
            }
            expose.put("route", Map.of(
                    "parentRefs", List.of(parent),
                    "hosts", List.of(h.getHost())));
        } else if ("loadBalancer".equals(mode)) {
            expose.put("loadBalancer", Map.of("name", "harbor", "ports", https
                    ? Map.of("httpPort", h.getPort(), "httpsPort", h.getHttpsPort())
                    : Map.of("httpPort", h.getPort())));
        } else {
            Map<String, Object> nodePorts = new LinkedHashMap<>();
            nodePorts.put("http", Map.of("port", 80, "nodePort", h.getNodePort()));
            if (https) {
                nodePorts.put("https", Map.of("port", 443, "nodePort", h.getHttpsNodePort()));
            }
            expose.put("nodePort", Map.of("name", "harbor", "ports", nodePorts));
        }
        return expose;
    }

    /** 将 Harbor 配置合入安装参数。 */
    static List<ReleaseSpec> applyHarborValues(List<ReleaseSpec> releases, HarborInstallRequest h) {
        boolean https = Boolean.TRUE.equals(h.getHttps());

        Map<String, Object> values = new LinkedHashMap<>();
        // 只生成所选暴露方式的配置，按 TLS 终止位置决定是否启用 Harbor 自身的 HTTPS。
        values.put("expose", harborExposeValues(h));
        // 即使由网关终止 TLS，仍要为客户端生成 HTTPS 访问地址。
        values.put("externalURL", (https ? "https://" : "http://") + harborAuthority(h));
        // 启用出网代理时，补齐缺省的 HTTPS 代理和免代理地址。
        Map<String, Object> proxy = new LinkedHashMap<>();
        if (releases.stream().anyMatch(r -> r.contractValues().containsKey("proxy"))) {
            // 深合并不会删除旧键。仅重置平台管理的三个值，保留 Chart 中的其他代理选项。
            proxy.put("httpProxy", "");
            proxy.put("httpsProxy", "");
            proxy.put("noProxy", "");
        }
        proxy.putAll(harborProxyValues(h));
        if (!proxy.isEmpty()) {
            values.put("proxy", proxy);
        }

        // 外部数据库：口令走 Secret（键 password），values 里只引用名字
        if ("external".equals(h.getDatabaseMode())) {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("host", h.getDbHost());
            ext.put("port", String.valueOf(h.getDbPort()));
            ext.put("username", h.getDbUsername());
            ext.put("coreDatabase", h.getDbName());
            ext.put("sslmode", h.getDbSslMode());
            ext.put("existingSecret", HARBOR_EXTERNAL_DB_SECRET);
            values.put("database", Map.of("type", "external", "external", ext));
        } else {
            // Core 会无条件优先读取 external.existingSecret，必须清掉从旧快照继承的引用。
            values.put("database", Map.of("type", "internal", "external", Map.of("existingSecret", "")));
        }
        // 外部 Redis：chart 的 helper 用 lookup 读 Secret（REDIS_PASSWORD / REDIS_USERNAME）
        if ("external".equals(h.getRedisMode())) {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("addr", h.getRedisAddr());
            if (h.getRedisUsername() != null && !h.getRedisUsername().isBlank()) {
                ext.put("username", h.getRedisUsername());
            }
            ext.put("existingSecret", HARBOR_EXTERNAL_REDIS_SECRET);
            values.put("redis", Map.of("type", "external", "external", ext));
        } else {
            // 切回内置 Redis 时清除旧配置中的外部凭据引用。
            values.put("redis", Map.of("type", "internal", "external", Map.of("existingSecret", "")));
        }

        List<ReleaseSpec> out = new ArrayList<>(releases.size());
        // 将本次生成的访问方式和数据源配置合入各 release，保留其余安装参数。
        for (ReleaseSpec r : releases) {
            out.add(r.withContractValues(DeepMerge.merge(r.contractValues(), values)));
        }
        return out;
    }

    /** 暂停覆盖只用于下发，快照保留恢复时所需的原副本数。 */
    static List<ReleaseSpec> pauseHarborApplications(List<ReleaseSpec> releases) {
        // 暂停期间将 core、jobservice 和 registry 缩容到零，并关闭 Helm 迁移钩子。
        Map<String, Object> overrides = Map.of(
                "core", Map.of("replicas", 0),
                "jobservice", Map.of("replicas", 0),
                "registry", Map.of("replicas", 0),
                "enableMigrateHelmHook", false);
        // 为每条发布生成执行副本，不能覆盖用于编辑回填的原始参数。
        return releases.stream()
                .map(r -> r.withContractValues(DeepMerge.merge(r.contractValues(), overrides)))
                .toList();
    }
}
