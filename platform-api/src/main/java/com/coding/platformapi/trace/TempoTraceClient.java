package com.coding.platformapi.trace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Tempo 的 HTTP 查询（平台自研 trace 查看的数据源）。
 *
 * <p>平台-api 跑在管理集群里，直接查 Tempo 的 {@code :3200}；业务集群的 trace 已由各自的 collector
 * 回传到这里，所以查询**只打管理集群这一份**。
 *
 * <p>Tempo 的 trace-by-ID 在不同版本里把 batch 字段叫 {@code batches}（Tempo 2.x）或
 * {@code resourceSpans}（OTLP 兼容），解析两种都接受。
 */
@Component
public class TempoTraceClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern QUERY_POSITION = Pattern.compile("\\bline (\\d{1,9}), col (\\d{1,9})\\b");

    // 现网 Tempo 曾在第 1025 列解析失败。按含 select 的完整 TraceQL 计算 UTF-8 字节，留出余量。
    private static final int MAX_TRACEQL_BYTES = 1000;
    private static final int MAX_SEARCH_LIMIT = 200;
    private static final String SPAN_FIELDS = " | select(resource.service.name, name)";
    private static final String SERVICE_FIELD = " | select(resource.service.name)";

    private final RestClient restClient;
    private final String baseUrl;

    /** ⚠️ 必须标 {@code @Autowired} —— 本类还有第二个（包级私有、给测试注入 RestClient 的）构造器。 */
    @Autowired
    public TempoTraceClient(
            @Value("${platform.tempo.query-url:http://platform-tempo.monitor.svc:3200}") String baseUrl) {
        this(defaultRestClient(), baseUrl);
    }

    /** 测试用：注入绑定了 MockRestServiceServer 的 RestClient */
    TempoTraceClient(RestClient restClient, String baseUrl) {
        this.restClient = restClient;
        this.baseUrl = trimSlash(baseUrl);
    }

    private static RestClient defaultRestClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(30000);
        return RestClient.builder().requestFactory(factory).build();
    }

    /** TraceQL 搜索；时间范围缺省最近 1 小时，limit 1..200。 */
    public List<TraceSummaryDTO> search(TraceSearchRequest req) {
        return search(req, List.of());
    }

    /**
     * 按查询条件和调用者的可见范围搜索链路。
     *
     * @param req 链路搜索条件，起止时间使用秒级 Unix 时间戳，传 {@code null} 时使用默认查询条件
     * @param scopes 按集群、空间、分配 ID 整组匹配，超长条件分批查询。空集合仅用于平台视图。
     */
    public List<TraceSummaryDTO> search(TraceSearchRequest req, List<TraceScope> scopes) {
        TraceSearchRequest r = req == null ? new TraceSearchRequest() : req;
        long end = r.getEnd() != null ? r.getEnd() : System.currentTimeMillis() / 1000;
        long start = r.getStart() != null ? r.getStart() : end - 3600;
        if (start >= end) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "trace 查询的时间范围不合法（start 必须早于 end）");
        }
        int limit = r.getLimit() == null ? 20 : Math.max(1, Math.min(MAX_SEARCH_LIMIT, r.getLimit()));

        List<TraceQuery> queries = traceQlVariants(r.getClusterName(), r.getNamespace(), r.getServiceName(),
                r.getErrorsOnly(), r.getMinDurationMs(), scopes, SPAN_FIELDS);
        List<TraceSummaryDTO> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (TraceQuery q : queries) {
            // 各批共用去重集合，保留首次命中的摘要，全部合并后才做跨批排序与截断。
            JsonNode traces = searchTraces(q.search(), start, end, limit);
            appendSummaries(traces, q.scopeCount() > 0, seen, out);
        }
        if (queries.size() > 1) {
            // 多批结果要自己按时间倒序再截断（单批保持 Tempo 返回的顺序）
            out.sort(Comparator.comparing((TraceSummaryDTO d) ->
                    d.getStartTimeUnixNano() == null ? "" : d.getStartTimeUnixNano()).reversed());
            if (out.size() > limit) {
                out = new ArrayList<>(out.subList(0, limit));
            }
        }
        return out;
    }

    /** 受租户范围限制时只返回命中的 Span，避免引入其他空间的根服务和全链路统计。 */
    private void appendSummaries(JsonNode traces, boolean scoped, Set<String> seen, List<TraceSummaryDTO> out) {
        for (JsonNode t : traces) {
            String traceId = text(t.path("traceID"));
            if (traceId != null && !seen.add(traceId)) {
                continue; // 切批后同一条 trace 可能被两批都命中
            }
            if (scoped) {
                // 根 span 和 serviceStats 可能来自其他租户。只取 TraceQL 命中的 span。
                JsonNode set = matchedSpanSet(t);
                JsonNode match = set.path("spans").path(0);
                // 只解析命中 span 的属性，避免从跨租户链路的根节点取服务信息。
                Map<String, String> fields = attributes(match.path("attributes"));
                // 优先使用命中 span 自身的操作名，缺失时再读取同一 span 的 name 属性。
                String operation = text(match.path("name"));
                // 从同一个命中 span 生成摘要，时长从纳秒换算为毫秒，不使用全链路的服务统计。
                out.add(new TraceSummaryDTO(traceId, matchedService(fields),
                        StringUtils.hasText(operation) ? operation : fields.get("name"),
                        text(match.path("startTimeUnixNano")),
                        match.has("durationNanos") ? match.path("durationNanos").asLong() / 1_000_000 : null,
                        null, set.has("matched") ? set.path("matched").asInt() : null));
                continue;
            }
            out.add(new TraceSummaryDTO(
                    traceId,
                    text(t.path("rootServiceName")),
                    text(t.path("rootTraceName")),
                    text(t.path("startTimeUnixNano")),
                    durationMs(t),
                    serviceCount(t),
                    spanCount(t)));
        }
    }

    private JsonNode searchTraces(String query, long start, long end, int limit) {
        URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/api/search")
                .queryParam("q", query)
                .queryParam("start", start)
                .queryParam("end", end)
                .queryParam("limit", limit)
                .build().encode().toUri();
        return getJson(uri).path("traces");
    }

    private static JsonNode matchedSpanSet(JsonNode trace) {
        JsonNode set = trace.path("spanSets").path(0);
        return set.isMissingNode() ? trace.path("spanSet") : set;
    }

    private static String matchedService(Map<String, String> fields) {
        // TraceQL 选择 resource.service.name 后，Tempo 也可能用去掉前缀的 service.name 返回。
        String service = fields.get("resource.service.name");
        return StringUtils.hasText(service) ? service : fields.get("service.name");
    }

    /**
     * 耗时：优先用顶层 {@code durationMs}；部分 Tempo 版本的 /api/search 不返回它 ——
     * 退回到根 span 的 {@code durationNanos}（根 span 的耗时就是整条 trace 的耗时）。
     */
    private static Long durationMs(JsonNode trace) {
        if (trace.path("durationMs").isNumber()) {
            return trace.path("durationMs").asLong();
        }
        JsonNode spans = trace.path("spanSet").path("spans");
        if (spans.size() == 0) {
            spans = trace.path("spanSets").path(0).path("spans");
        }
        if (spans.size() > 0) {
            // 从首个匹配 span 补取时长，只有正值才换算为毫秒。
            long nanos = parseLong(text(spans.get(0).path("durationNanos")));
            return nanos > 0 ? nanos / 1_000_000 : null;
        }
        return null;
    }

    /** 涉及几个服务（serviceStats 的条目数） */
    private static int serviceCount(JsonNode trace) {
        JsonNode stats = trace.path("serviceStats");
        return stats.isObject() ? stats.size() : 0;
    }

    /** span 总数：各服务 spanCount 之和 */
    private static int spanCount(JsonNode trace) {
        int total = 0;
        for (JsonNode stat : trace.path("serviceStats")) {
            JsonNode count = stat.path("spanCount");
            if (count.isNumber()) {
                total += count.asInt();
            }
        }
        return total;
    }

    /** 某集群下出现过的 service.name 列表（Tempo v2 标签值；页面下拉候选，失败由调用方展示） */
    public List<String> serviceNames(String clusterName, Long start, Long end) {
        return serviceNames(clusterName, null, start, end, List.of());
    }

    /** 同上，叠加租户可见范围（空 = 平台管理员） */
    public List<String> serviceNames(String clusterName, Long start, Long end,
                                     List<TraceScope> scopes) {
        return serviceNames(clusterName, null, start, end, scopes);
    }

    /** 同上，可再按命名空间收窄（顶栏/页面筛选） */
    public List<String> serviceNames(String clusterName, String namespace, Long start, Long end,
                                     List<TraceScope> scopes) {
        long to = end != null ? end : System.currentTimeMillis() / 1000;
        long from = start != null ? start : to - 3600;
        if (from >= to) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "trace 查询的时间范围不合法（start 必须早于 end）");
        }
        // 租户范围可能被切批（见 search 的注释）：候选值取并集
        Set<String> values = new TreeSet<>();
        for (TraceQuery q : traceQlVariants(clusterName, namespace, null, null, null, scopes, SERVICE_FIELD)) {
            // Tempo 标签接口在多个分配用 OR 组合时可能返回其他空间的服务。此时直接查匹配的 Span。
            if (q.scopeCount() <= 1 && collectServiceTags(q, from, to, values)) {
                continue;
            }
            // 多分配查询或单分配没有标签时，仅从匹配当前租户范围的 Span 补充服务名。
            for (JsonNode trace : searchTraces(q.search(), from, to, MAX_SEARCH_LIMIT)) {
                collectMatchedServices(trace, values);
            }
        }
        return new ArrayList<>(values);
    }

    /** 无分配过滤或标签接口返回了条目时完成查询。单分配且结果为空时才补查历史链路。 */
    private boolean collectServiceTags(TraceQuery q, long from, long to, Set<String> values) {
        URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/api/v2/search/tag/resource.service.name/values")
                .queryParam("q", q.selector())
                .queryParam("start", from)
                .queryParam("end", to)
                .build().encode().toUri();
        JsonNode tags = getJson(uri).path("tagValues");
        for (JsonNode item : tags) {
            String value = text(item.path("value"));
            if (StringUtils.hasText(value)) {
                values.add(value);
            }
        }
        return q.scopeCount() == 0 || !tags.isEmpty();
    }

    /** 仅使用命中范围的 Span 属性，不能从链路根节点推断服务归属。 */
    private static void collectMatchedServices(JsonNode trace, Set<String> values) {
        for (JsonNode span : matchedSpanSet(trace).path("spans")) {
            // 补查服务名时仍只读取命中范围的 span，避免引入其他租户的根服务。
            String service = matchedService(attributes(span.path("attributes")));
            if (StringUtils.hasText(service)) {
                values.add(service);
            }
        }
    }

    /** 按 traceId 取完整调用链，拍平成按开始时间排序的 span 列表。 */
    public TraceDetailDTO get(String traceId) {
        if (traceId == null || !traceId.matches("[0-9a-fA-F]{16,32}")) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "非法的 traceId：" + traceId);
        }
        URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                .path("/api/traces/{traceId}")
                .buildAndExpand(traceId).encode().toUri();

        // 404 对 trace-by-id 有特定含义：该 trace 没有被导出（采样率 < 100% 时日志里的
        // 未采样 traceId 就会出现），或已超出 Tempo 保留期 —— 与「Tempo 不可达」区分开。
        JsonNode body = getJson(uri, EnumResponseType.TRACE_NOT_FOUND);
        JsonNode batches = body.path("batches");
        if (!batches.isArray()) {
            batches = body.path("resourceSpans");
        }

        List<SpanDTO> spans = new ArrayList<>();
        for (JsonNode batch : batches) {
            Map<String, String> resource = attributes(batch.path("resource").path("attributes"));
            String service = resource.get("service.name");
            String cluster = resource.get("cluster.name");
            String namespace = resource.get("k8s.namespace.name");
            JsonNode scopes = batch.path("scopeSpans");
            if (!scopes.isArray()) {
                scopes = batch.path("scope_spans");
            }
            for (JsonNode scope : scopes) {
                for (JsonNode s : scope.path("spans")) {
                    spans.add(span(s, service, cluster, namespace, resource.get("platform.allocation.id")));
                }
            }
        }
        spans.sort(Comparator.comparingLong(s -> parseLong(s.getStartTimeUnixNano())));
        return new TraceDetailDTO(traceId, spans);
    }

    private JsonNode getJson(URI uri) {
        return getJson(uri, null);
    }

    /**
     * @param notFound 仅详情端点的 404 表示未找到链路，其他端点仍按 Tempo 查询失败处理。
     */
    private JsonNode getJson(URI uri, EnumResponseType notFound) {
        String text;
        try {
            text = restClient.get()
                    .uri(uri)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 404 && notFound != null) {
                throw new CloudPlatformException(notFound);
            }
            // 仅展示 TraceQL 解析的位置，查询语句和响应正文可能包含租户数据。
            String suffix = status == 400 ? queryPosition(e.getResponseBodyAsString()) : "";
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Tempo 查询失败：HTTP " + status + suffix);
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "Tempo 不可达，请检查链路追踪服务状态", e);
        }
        try {
            return text == null ? JSON.createObjectNode() : JSON.readTree(text);
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "Tempo 返回了无法解析的 JSON", e);
        }
    }

    private static SpanDTO span(JsonNode s, String service, String cluster, String namespace, String allocationId) {
        // 纳秒时间戳可能为文本或数值，先统一解析起始时间。
        long start = parseLong(textOrNumber(s.path("startTimeUnixNano")));
        // 结束时间使用相同的纳秒单位，供计算跨度并保留原始精度。
        long end = parseLong(textOrNumber(s.path("endTimeUnixNano")));
        // 起止时间以纳秒字符串返回，展示时长换算为毫秒，结束早于开始时按零处理。
        return new SpanDTO(
                text(s.path("spanId")),
                text(s.path("parentSpanId")),
                text(s.path("name")),
                service, cluster, namespace, allocationId,
                String.valueOf(start), String.valueOf(end),
                end >= start ? (end - start) / 1_000_000 : 0L,
                text(s.path("status").path("code")),
                attributes(s.path("attributes")));
    }

    private static Map<String, String> attributes(JsonNode array) {
        Map<String, String> out = new LinkedHashMap<>();
        if (array == null || !array.isArray()) {
            return out;
        }
        for (JsonNode a : array) {
            String key = text(a.path("key"));
            if (key != null) {
                out.put(key, otlpValue(a.path("value")));
            }
        }
        return out;
    }

    private static String otlpValue(JsonNode v) {
        if (v == null) {
            return "";
        }
        for (String field : List.of("stringValue", "intValue", "boolValue", "doubleValue")) {
            String value = text(v.path(field));
            if (value != null) {
                return value;
            }
        }
        JsonNode array = v.path("arrayValue").path("values");
        if (array.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode item : array) {
                parts.add(otlpValue(item));
            }
            return String.join(",", parts);
        }
        return v.toString();
    }

    /**
     * 链路查询的筛选及投影条件。
     *
     * @param selector 链路选择条件
     * @param projection 查询投影字段
     * @param scopeCount 查询涉及的作用域数量
     */
    private record TraceQuery(String selector, String projection, int scopeCount) {
        String search() {
            return selector + projection;
        }
    }

    /**
     * 生成查询链路时使用的 TraceQL 候选表达式。
     *
     * @param namespace 资源所属的命名空间
     */
    private static List<TraceQuery> traceQlVariants(String cluster, String namespace, String service,
                                                   Boolean errorsOnly, Integer minDurationMs,
                                                   List<TraceScope> scopes, String projection) {
        boolean tenant = scopes != null && !scopes.isEmpty();
        List<String> conditions = new ArrayList<>();
        // 租户查询的集群和空间由下方完整的分配条件提供，不再重复拼入。
        if (!tenant && StringUtils.hasText(cluster)) {
            conditions.add("resource.cluster.name = \"" + escape(cluster) + "\"");
        }
        if (!tenant && StringUtils.hasText(namespace)) {
            conditions.add("resource.k8s.namespace.name = \"" + escape(namespace) + "\"");
        }
        if (StringUtils.hasText(service)) {
            conditions.add("resource.service.name = \"" + escape(service) + "\"");
        }
        if (Boolean.TRUE.equals(errorsOnly)) {
            conditions.add("status = error");
        }
        if (minDurationMs != null && minDurationMs > 0) {
            conditions.add("duration >= " + minDurationMs + "ms");
        }
        String base = String.join(" && ", conditions);
        if (!tenant) {
            String selector = base.isEmpty() ? "{}" : "{ " + base + " }";
            if (utf8Bytes(selector) > MAX_TRACEQL_BYTES) {
                throw queryTooLong();
            }
            return List.of(new TraceQuery(selector, "", 0));
        }

        String prefix = base.isEmpty() ? "{ (" : "{ " + base + " && (";
        String suffix = ") }";
        String separator = " || ";
        // 按 UTF-8 字节数分批，先为公共条件和返回字段预留空间。单条分配条件超限时直接拒绝。
        int capacity = MAX_TRACEQL_BYTES - utf8Bytes(prefix + suffix + projection);
        List<TraceQuery> out = new ArrayList<>();
        List<String> batch = new ArrayList<>();
        int used = 0;
        for (TraceScope scope : scopes) {
            if (StringUtils.hasText(cluster) && !cluster.equals(scope.clusterName())) {
                continue;
            }
            if (StringUtils.hasText(namespace) && !namespace.equals(scope.namespace())) {
                continue;
            }
            // 每个分支同时匹配集群、命名空间和分配 ID，避免同名空间重新分配后混入旧链路。
            String clause = "(resource.cluster.name = \"" + escape(scope.clusterName())
                    + "\" && resource.k8s.namespace.name = \"" + escape(scope.namespace())
                    + "\" && resource.platform.allocation.id = \"" + escape(scope.allocationId()) + "\")";
            int bytes = utf8Bytes(clause);
            if (bytes > capacity) {
                throw queryTooLong();
            }
            if (!batch.isEmpty() && used + separator.length() + bytes > capacity) {
                out.add(new TraceQuery(prefix + String.join(separator, batch) + suffix, projection, batch.size()));
                batch.clear();
                used = 0;
            }
            used += (batch.isEmpty() ? 0 : separator.length()) + bytes;
            batch.add(clause);
        }
        // 租户与请求范围无交集时不发任何查询，不能回退到平台全量查询。
        if (!batch.isEmpty()) {
            out.add(new TraceQuery(prefix + String.join(separator, batch) + suffix, projection, batch.size()));
        }
        return out;
    }

    private static int utf8Bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static CloudPlatformException queryTooLong() {
        return new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                "链路查询条件过长，请缩短服务名或其他筛选条件");
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 只重建由两个有限长度数字组成的行列信息，禁止直接拼接错误正文。 */
    private static String queryPosition(String body) {
        if (body == null) {
            return "";
        }
        Matcher position = QUERY_POSITION.matcher(body);
        return position.find() ? "（line " + position.group(1) + ", col " + position.group(2) + "）" : "";
    }

    private static long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            // 数值格式不合法时按零处理，调用方无法据此区分输入为零和解析失败。
            return 0;
        }
    }

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asString(null);
    }

    /** 时间戳在 OTLP JSON 里通常是字符串，但某些版本会输出数字 —— 两种都接受 */
    private static String textOrNumber(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String value = node.asString(null);
        return value != null ? value : node.toString();
    }

    private static String trimSlash(String value) {
        String v = value == null ? "" : value.trim();
        return v.endsWith("/") ? v.substring(0, v.length() - 1) : v;
    }
}
