package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.platformapi.metrics.model.PromApiResponse;
import com.coding.platformapi.metrics.model.PromQueryData;
import com.coding.platformapi.metrics.model.PromResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.TypeFactory;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thanos Query 通用收发：只收**完整 promql** + 时间参数 + 反序列化目标类，返回 {@code List<PromResult<T>>}。
 * <p>全局单端点、无鉴权；两个方法都自动带 {@code dedup=true&partial_response=true}。
 * 不感知枚举、不感知业务——具体拼哪条查询由调用方（MetricsService）决定。
 */
@Component
public class ThanosQueryClient {

    private final String baseUrl;
    private final TenantMetricScope scope;
    private final RestClient restClient;
    private final RestClient monitorClient;
    private final JsonMapper jsonMapper;

    /**
     * 常规查询和监控查询都按当前租户范围约束 PromQL。常规查询的连接和读取超时分别为 10 秒、60 秒，
     * 监控查询分别为 2 秒、7 秒。
     *
     * @param baseUrl Thanos 查询服务的基础地址
     * @param scope 按当前身份限制查询范围的规则
     */
    public ThanosQueryClient(@Value("${thanos.query.url}") String baseUrl, TenantMetricScope scope) {
        this.scope = scope;
        this.baseUrl = baseUrl;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        // 跨集群区间查询，读超时放宽
        factory.setReadTimeout(60_000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
        SimpleClientHttpRequestFactory monitorFactory = new SimpleClientHttpRequestFactory();
        monitorFactory.setConnectTimeout(2_000);
        monitorFactory.setReadTimeout(7_000);
        this.monitorClient = RestClient.builder().requestFactory(monitorFactory).build();
        // 专用 lenient mapper：envelope/标签用默认命名（resultType/errorType 为 camelCase），不套全局 snake_case
        this.jsonMapper = JsonMapper.builder()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .build();
    }

    /** 拓扑需要区分集群采集状态与当前租户可见的样本。 */
    boolean tenantView() {
        return scope.tenantView();
    }

    /** 拓扑查询保留部分响应，使用监控短连接与读取超时，避免过期请求持续占用线程。 */
    public <T> List<PromResult<T>> topology(String sql, Class<T> labels) {
        Map<String, String> params = common();
        params.put("timeout", "6s");
        // 拓扑使用短超时客户端发起即时查询，允许返回部分数据，缺少结果集时返回空列表。
        return unwrap(post(monitorClient, "/api/v1/query", params, sql, labels));
    }

    /** 即时查询 → vector。time 可空（空 = now） */
    public <T> List<PromResult<T>> query(String sql, String time, Class<T> labels) {
        Map<String, String> p = common();
        if (time != null && !time.isBlank()) {
            p.put("time", time);
        }
        // 常规即时查询允许省略时间，未指定时由查询端确定取样时刻。
        return unwrap(post(restClient, "/api/v1/query", p, sql, labels));
    }

    /** 区间查询返回矩阵，默认允许部分响应。需要完整结果的调用方使用 {@link #queryCompleteRange}。 */
    public <T> List<PromResult<T>> queryRange(String sql, long start, long end, int step, Class<T> labels) {
        return range(sql, start, end, step, labels, true);
    }

    /** 历史对比要求所有数据源完整响应，使用常规区间查询的读取超时。 */
    public <T> List<PromResult<T>> queryCompleteRange(String sql, long start, long end, int step, Class<T> labels) {
        return range(sql, start, end, step, labels, false);
    }

    private <T> List<PromResult<T>> range(String sql, long start, long end, int step, Class<T> labels, boolean partial) {
        Map<String, String> p = common();
        p.put("partial_response", String.valueOf(partial));
        p.put("start", String.valueOf(start));
        p.put("end", String.valueOf(end));
        p.put("step", String.valueOf(step));
        // 区间查询共享同一路径，是否接受部分响应由调用场景传入。
        return unwrap(post(restClient, "/api/v1/query_range", p, sql, labels));
    }

    /** 应用健康判定需要完整响应，单数据源超时后仍可展示其余数据源。 */
    public <T> List<PromResult<T>> monitor(String sql, long start, long end, int step, boolean instant, Class<T> labels) {
        Map<String, String> p = common();
        p.put("partial_response", "false");
        p.put("timeout", "6s");
        if (instant) {
            p.put("time", String.valueOf(end));
        }
        else {
            p.put("start", String.valueOf(start));
            p.put("end", String.valueOf(end));
            p.put("step", String.valueOf(step));
        }
        // 监控查询要求完整响应，按即时或区间模式选择与上方时间参数对应的接口。
        return unwrap(post(monitorClient, instant ? "/api/v1/query" : "/api/v1/query_range", p, sql, labels));
    }

    /** 两个方法共用的通用参数 */
    private Map<String, String> common() {
        LinkedHashMap<String, String> m = new LinkedHashMap<String, String>();
        m.put("dedup", "true");
        m.put("partial_response", "true");
        return m;
    }

    private <T> List<PromResult<T>> unwrap(PromQueryData<PromResult<T>> data) {
        return data.getResult() != null ? data.getResult() : List.of();
    }

    /** 检查查询语句并向 Thanos 提交指标查询，解析返回的时间序列。 */
    @SuppressWarnings("unchecked")
    private <T> PromQueryData<PromResult<T>> post(RestClient client, String path, Map<String, String> params, String sql, Class<T> labels) {
        if (sql == null || sql.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "查询语句为空（该 MetricQuery 模板尚未填写）");
        }
        // POST：参数走 form body（application/x-www-form-urlencoded），不再拼进 URL query string
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        params.forEach(form::add);
        // 在发送前将租户可访问的分配范围写入查询表达式，限制所有共用该入口的指标请求。
        form.add("query", scope.restrict(sql));

        TypeFactory tf = jsonMapper.getTypeFactory();
        // 以调用方指定的标签类型构造嵌套响应类型，保留每条结果所需的维度。
        JavaType type = tf.constructParametricType(PromApiResponse.class,
                tf.constructParametricType(PromQueryData.class,
                        tf.constructParametricType(PromResult.class, labels)));

        StatusBody sb;
        try {
            sb = client.post()
                    .uri(buildUri(path))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .exchange((req, res) -> new StatusBody(res.getStatusCode().value(), res.bodyTo(String.class)));
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "查询 Thanos 失败，请检查监控服务状态", e);
        }
        if (sb.body() == null || sb.body().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Thanos 返回空响应 (HTTP " + sb.status() + ")");
        }

        PromApiResponse<PromQueryData<PromResult<T>>> resp;
        try {
            resp = jsonMapper.readValue(sb.body(), type);
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "Thanos 响应解析失败（HTTP " + sb.status() + "）", e);
        }
        if (resp == null || !"success".equals(resp.getStatus()) || resp.getData() == null) {
            // error 和 errorType 均来自上游，可能带出查询表达式和租户条件。
            throw new CloudPlatformException(EnumResponseType.ERROR, "Thanos 查询失败（HTTP " + sb.status() + "）");
        }
        return resp.getData();
    }

    /**
     * 拼**绝对 URI**（baseUrl + path，不带 query）。POST 参数全走 form body，
     * 故 promql 里的 {@code {...}} 不会进 URL、也不会被当 URI 模板变量解析。
     */
    private URI buildUri(String path) {
        return UriComponentsBuilder.fromUriString(baseUrl).path(path).build().toUri();
    }

    /**
     * HTTP 状态码 + 原始响应体
     *
     * @param status HTTP 状态码
     * @param body 响应正文
     */
    private record StatusBody(int status, String body) {
    }
}
