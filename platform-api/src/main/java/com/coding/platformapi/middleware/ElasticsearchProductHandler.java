package com.coding.platformapi.middleware;

import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.middleware.MiddlewareExposure.Endpoint;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.middleware.MiddlewareConnections.credential;
import static com.coding.platformapi.middleware.MiddlewareConnections.host;
import static com.coding.platformapi.middleware.MiddlewareConnections.line;
import static com.coding.platformapi.middleware.MiddlewareConnections.svc;
import static com.coding.platformapi.middleware.MiddlewareConnections.view;

/** Elasticsearch 从已保存的 TLS 和 Kibana 开关生成连接与暴露端点，兼容旧实例缺省值。 */
@Component("elasticsearch")
public final class ElasticsearchProductHandler implements MiddlewareProductHandler {
    private final JsonMapper jsonMapper;

    public ElasticsearchProductHandler(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String name = instance.getName();
        String ns = instance.getNamespace();
        List<Line> endpoints = new ArrayList<>();
        List<Line> credentials = new ArrayList<>();
        // 旧配置缺少 TLS 开关时仍使用 HTTPS。Kibana 只有明确关闭才从页面隐藏。
        String scheme = tlsEnabled(instance) ? "https" : "http";
        endpoints.add(line(scheme.toUpperCase() + " 接口", scheme + "://" + svc(ns, name + "-es-http", 9200)));
        if (!Boolean.FALSE.equals(specFlag(instance, "kibana"))) {
            endpoints.add(line("Kibana", scheme + "://" + svc(ns, name + "-kb-http", 5601)));
        }
        credentials.add(line("用户名", "elastic"));
        credentials.add(line("密码", "Secret " + name + "-es-elastic-user，键 elastic"));
        // 应用依赖只注入 Elasticsearch，连接协议与页面展示相同。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, name + "-es-http"), 9200)
                .secret(credential(instance, false), null, "elastic")
                .extra(Map.of("scheme", scheme, "username", "elastic")).build();
        return view(instance, endpoints, credentials, MiddlewareConnections.CLUSTER_NOTE, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        String name = instance.getName();
        List<Endpoint> out = new ArrayList<>();
        // 开了 TLS：网关 HTTP 不终止 TLS，走 TCP 透传（客户端直接对 ES 握手）
        String protocol = Boolean.FALSE.equals(spec.get("tls")) ? "HTTP" : "TCP";
        out.add(new Endpoint("http", "ES 接口", name + "-es-http", 9200, protocol));
        if (!Boolean.FALSE.equals(spec.get("kibana"))) {
            out.add(new Endpoint("kibana", "Kibana", name + "-kb-http", 5601, protocol));
        }
        return new MiddlewareExposure(out, null);
    }

    /** 快照缺少 TLS 开关或无法读取时沿用安全默认值。 */
    private boolean tlsEnabled(PlatformMiddlewareInstance instance) {
        String raw = instance.getSpecJson();
        if (raw == null || raw.isBlank()) {
            return true;
        }
        try {
            Map<?, ?> spec = jsonMapper.readValue(raw, Map.class);
            return !Boolean.FALSE.equals(spec.get("tls"));
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** 兼容缺少 Kibana 标记的旧台账。 */
    private Boolean specFlag(PlatformMiddlewareInstance instance, String key) {
        String raw = instance.getSpecJson();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Object v = jsonMapper.readValue(raw, Map.class).get(key);
            return v instanceof Boolean b ? b : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
