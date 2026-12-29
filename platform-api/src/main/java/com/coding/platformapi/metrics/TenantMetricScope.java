package com.coding.platformapi.metrics;

import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 处理服务端固定的指标模板。租户选择器始终在 range、rate 和聚合之前限定分配范围。 */
@Component
@RequiredArgsConstructor
public class TenantMetricScope {
    private final AuthContext auth;
    private final PlatformTenantNamespaceMapper allocations;
    private static final String EDGE_SELECTOR = "{__name__=~\"istio_requests_total|istio_tcp_sent_bytes_total\",";
    private static final Pattern TOKEN = Pattern.compile(
            "\"(?:\\\\.|[^\"\\\\])*+\"|'(?:\\\\.|[^'\\\\])*+'|([a-zA-Z_:][a-zA-Z0-9_:]*)?\\{");

    /** 只有租户视角使用分配范围内的流量作为采集依据，平台继续使用集群哨兵。 */
    boolean tenantView() {
        return StringUtils.hasText(auth.hatTenantId());
    }

    /** 按租户范围限制指标查询。 */
    public String restrict(String query) {
        String tenant = auth.hatTenantId();
        if (!StringUtils.hasText(tenant)) {
            if (auth.isPlatformSide()) {
                return query;
            }
            throw new IllegalStateException("无法确认监控查询身份");
        }
        // 只接纳已记录命名空间 UID 的分配。查询标签由集群名、空间名和分配 ID 组成。
        List<String> scopes = allocations.listActiveByTenant(tenant).stream()
                .filter(a -> StringUtils.hasText(a.getNamespaceUid()) && StringUtils.hasText(a.getClusterName())
                        && StringUtils.hasText(a.getNamespace()) && StringUtils.hasText(a.getId()))
                .map(a -> a.getClusterName() + "/" + a.getNamespace() + "/" + a.getId())
                .distinct().toList();
        if (scopes.isEmpty()) {
            throw new IllegalStateException("没有可查询的有效空间分配");
        }
        // 将有效分配组合成转义后的匹配表达式，再注入查询所需的租户范围标签。
        return restrict(query, AppMonitorQueries.names(scopes));
    }

    /** 按租户范围限制指标查询。 */
    static String restrict(String query, String scopes) {
        boolean topology = query.contains("source_workload, destination_workload")
                || query.contains(EDGE_SELECTOR) || query.startsWith("count(istio_build{");
        String match = "platform_scope=~\"" + scopes + "\",";
        // 拓扑模板还要匹配来源分配标签 platform_source_scope，普通指标只匹配 platform_scope。
        if (topology) {
            match += "platform_source_scope=~\"" + scopes + "\",";
        }
        Matcher m = TOKEN.matcher(query);
        StringBuilder out = new StringBuilder();
        boolean scoped = false;
        while (m.find()) {
            // 匹配器先完整消费引号内的字符串，避免把标签值里的左花括号当成选择器起点。
            if (!m.group().endsWith("{")) {
                continue;
            }
            String name = m.group(1);
            String selector;
            if (name == null && query.startsWith(EDGE_SELECTOR, m.start())) {
                // 原模板为两个指标共用的匿名选择器。
                selector = "{" + match;
            } else if ("istio_build".equals(name) && topology) {
                // 租户看不到集群哨兵。L7 和 L4 任一序列存在即可，且两端都必须属于该租户。
                selector = EDGE_SELECTOR + match;
            } else if (name != null && (topology ? AllocationMetrics.EDGES : AllocationMetrics.METRICS).contains(name)) {
                selector = (topology ? "platform_edge:" : "platform_alloc:") + name + "{" + match;
            } else {
                throw new IllegalArgumentException("指标未配置租户分配规则");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(selector));
            scoped = true;
        }
        if (!scoped) {
            throw new IllegalArgumentException("监控模板缺少资源选择器");
        }
        return m.appendTail(out).toString().replace("__name__=~\"istio_requests_total|istio_tcp_sent_bytes_total\"",
                "__name__=~\"platform_edge:istio_requests_total|platform_edge:istio_tcp_sent_bytes_total\"");
    }
}
