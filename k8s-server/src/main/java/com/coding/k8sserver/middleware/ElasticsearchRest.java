package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.EsIndexDetailDTO;
import com.coding.common.models.middleware.EsIndexSummaryDTO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极小的 Elasticsearch REST 客户端（只读：索引列表 / 索引结构 / 未分配分片）。
 *
 * <h3>这里是**唯一**一条 ES 的 HTTP 通道</h3>
 * 用户管理（{@link ElasticsearchUserAdapter}）也走 {@link #call}，不再各自拼一套。
 * 一套连接逻辑里躺着三个容易分叉的判断（scheme、CA、凭据），复制一份就是复制两份错的机会：
 * 真集群上已经踩过「关掉 TLS 后 ECK 照样生成证书 Secret，拿 Secret 当判据就会用 https 连明文端口」。
 *
 * <h3>连哪儿</h3>
 * ECK 一定建 {@code <名字>-es-http} 这个 Service（用户就是照它写连接串的），协议跟着 CR 的
 * {@code spec.http.tls} 走；https 时只信实例自己的 CA（{@code -es-http-certs-public} 的 {@code ca.crt}），
 * **不** trust-all。
 *
 * <h3>为什么用 HTTP 而不是 exec 进 Pod</h3>
 * 状态判定每轮都要读（列表页每次刷新一次），exec 要起一次 SPDY 会话，比一次内网 HTTP 贵得多；
 * 而且租户侧的 k8s RBAC 未必给 {@code pods/exec}。
 */
final class ElasticsearchRest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 浏览类请求：mapping 大的索引解析得慢，给宽一点 */
    private static final Duration BROWSE_TIMEOUT = Duration.ofSeconds(10);
    /** 状态归因：夹在列表刷新里，必须短 —— 宁可这条消息退化成「red」也不能拖慢整个列表 */
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(3);

    private static final String CAT_INDICES = "/_cat/indices?format=json"
            + "&h=index,health,status,pri,rep,docs.count,store.size,creation.date.string";
    private static final String CAT_SHARDS = "/_cat/shards?format=json"
            + "&h=index,shard,prirep,state,unassigned.reason";

    /** 降级消息里最多点几个索引名；再多就只说数量（消息列放不下） */
    private static final int MAX_NAMED_INDICES = 3;

    private ElasticsearchRest() {
    }

    // ================================================================== 入口

    /** 索引列表（按名字排序）。 */
    static List<EsIndexSummaryDTO> listIndices(KubernetesClient client, String namespace, String name) {
        return indicesFrom(get(client, namespace, name, null, CAT_INDICES, BROWSE_TIMEOUT));
    }

    /** 一个索引的 mapping / settings / aliases。 */
    static EsIndexDetailDTO indexDetail(KubernetesClient client, String namespace, String name,
                                        String index) {
        JsonNode body = get(client, namespace, name, null, "/" + encodeSegment(index), BROWSE_TIMEOUT);
        return detailFrom(index, body);
    }

    /**
     * 删除**一个**索引（数据一并删除，不可恢复）。
     *
     * <p>只接受一个具体的索引名：通配符、逗号列表、{@code _all} 在 ES 里都会一次删一片，
     * 这里先拒（不指望集群的 {@code action.destructive_requires_name} 一定开着）。
     * 别名、数据流的写索引、受限的系统索引由 ES 自己拒 —— 名字上判不准（同是 `.` 开头，
     * 有的超管能删有的不能），所以不在前面猜，而是把 ES 的拒绝翻译成人话（{@link #deleteRejection}）。
     */
    static void deleteIndex(KubernetesClient client, String namespace, String name, String index) {
        requireSingleIndexName(index);
        // 将已校验的单个索引名编码为一个路径段，避免名称中的特殊字符改变请求路径。
        HttpResponse<String> response = send(client, namespace, name, null, "DELETE",
                "/" + encodeSegment(index), null, BROWSE_TIMEOUT);
        if (response.statusCode() / 100 != 2) {
            // 从 ES 拒绝响应中提取可识别的业务原因，无法识别时回退到通用提示。
            String friendly = deleteRejection(index, response.body());
            throw new CloudPlatformException(EnumResponseType.ERROR, friendly != null ? friendly
                    : rejectedMessage(response));
        }
    }

    /**
     * ES 拒绝删除时为已识别的冲突提供处理建议，其他原因只报告 HTTP 状态。
     *
     * <ul>
     *   <li><b>受限系统索引</b>（{@code security_exception} + {@code restricted indices}）：
     *       ES 8 起 {@code superuser} 也不含受限索引的写权限，{@code .kibana*}、{@code .security*}
     *       以及它们数据流的 backing index（{@code .ds-.kibana_*}）都在此列。这是 ES 有意的保护，
     *       换账号、改平台权限都没用。</li>
     *   <li><b>数据流的写索引</b>：数据流至少要留一个写索引，只能删整个数据流或先 rollover。</li>
     * </ul>
     */
    static String deleteRejection(String index, String body) {
        JsonNode root;
        try {
            root = body == null || body.isBlank() ? null : JSON.readTree(body);
        } catch (Exception e) {
            return null;
        }
        JsonNode error = root == null ? null : root.get("error");
        if (error == null || !error.isObject()) {
            return null;
        }
        String type = text(error, "type");
        String reason = String.valueOf(text(error, "reason"));
        if ("security_exception".equals(type) && reason.contains("restricted indices")) {
            return "索引 " + index + " 是 Elasticsearch 的受限系统索引（由 ES / Kibana 自己维护），"
                    + "ES 不允许任何用户（包括 elastic 超管）删除它；这是 ES 的内置保护，不是平台权限问题。";
        }
        if (reason.contains("write index for data stream")) {
            return "索引 " + index + " 是数据流当前的写索引，不能单独删除：需要删除整个数据流，"
                    + "或先 rollover 让它不再是写索引。";
        }
        return null;
    }

    /** 一个具体索引名，不能是会命中多个索引的表达式。 */
    static void requireSingleIndexName(String index) {
        if (index == null || index.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少索引名");
        }
        String trimmed = index.trim();
        boolean pattern = trimmed.chars().anyMatch(c -> c == '*' || c == '?' || c == ',' || Character.isWhitespace(c))
                || trimmed.startsWith("-") || trimmed.startsWith("_");
        if (pattern || !trimmed.equals(index)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "只能按完整索引名删除一个索引，不支持通配符 / 列表 / _all：" + index);
        }
    }

    /**
     * 集群健康是 red 时，说明**到底是哪些主分片坏了**。
     * <p>返回 null = 没有未分配的主分片，调用方退回通用文案。
     *
     * @param es 调用方手里已有的 ES CR（状态判定本来就拿到了），避免再读一次
     */
    static String redSummary(KubernetesClient client, String namespace, String name,
                             GenericKubernetesResource es) {
        return redSummary(get(client, namespace, name, es, CAT_SHARDS, STATUS_TIMEOUT));
    }

    // ================================================================== 传输

    /**
     * 发一次 ES 请求，返回原始响应体。
     *
     * @param es   ES CR；null = 自己读一次（索引接口就是这样，读完正好用来判 scheme）
     * @param body 非 GET/DELETE 时的 JSON 请求体
     */
    static String call(KubernetesClient client, String namespace, String instanceName,
                       GenericKubernetesResource es, String method, String path,
                       Object body, Duration timeout) {
        HttpResponse<String> response = send(client, namespace, instanceName, es, method, path, body, timeout);
        if (response.statusCode() / 100 != 2) {
            throw new CloudPlatformException(EnumResponseType.ERROR, rejectedMessage(response));
        }
        return response.body();
    }

    private static String rejectedMessage(HttpResponse<String> response) {
        return "Elasticsearch 拒绝了请求（HTTP " + response.statusCode() + "）";
    }

    /** 发请求、拿响应，不判状态码（交给调用方：删除要按 ES 的错误体给说明）。 */
    private static HttpResponse<String> send(KubernetesClient client, String namespace, String instanceName,
                                             GenericKubernetesResource es, String method, String path,
                                             Object body, Duration timeout) {
        GenericKubernetesResource cr = es != null ? es
                : client.genericKubernetesResources(ElasticsearchMiddlewareAdapter.CRD)
                        .inNamespace(namespace).withName(instanceName).get();
        if (cr == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "读不到 Elasticsearch 实例的 CR：" + namespace + "/" + instanceName);
        }
        // 从当前实例的 Secret 读取内置用户口令，供本次请求认证。
        String password = password(client, namespace, instanceName);
        // 以实际实例配置决定访问协议，浏览和管理请求沿用相同的 TLS 口径。
        boolean https = ElasticsearchMiddlewareAdapter.tlsEnabled(specOf(cr));
        // 只有 HTTPS 连接读取 CA，缺少信任材料时不能自动切到 HTTP。
        String caPem = https ? caPemOf(client, namespace, instanceName) : null;
        String base = baseUrl(https, namespace, instanceName);

        // 将实例地址和操作路径拼成请求地址，认证头使用该实例的内置账号。
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(timeout)
                .header("Authorization", basic(ElasticsearchUserAdapter.BUILTIN, password))
                .header("Content-Type", "application/json");
        try {
            HttpRequest request = switch (method) {
                case "GET" -> builder.GET().build();
                case "DELETE" -> builder.DELETE().build();
                default -> builder.method(method, HttpRequest.BodyPublishers.ofString(
                        body == null ? "" : JSON.writeValueAsString(body), StandardCharsets.UTF_8)).build();
            };
            // 按本次连接的 TLS 设置创建客户端，响应状态码留给各操作分别处理。
            return httpClient(https, caPem, timeout).send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (CloudPlatformException e) {
            throw e;
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
            throw new CloudPlatformException(EnumResponseType.ERROR, "Elasticsearch 请求被中断");
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "调用 Elasticsearch 接口失败，请检查服务状态", e);
        }
    }

    private static JsonNode get(KubernetesClient client, String namespace, String name,
                                GenericKubernetesResource es, String path, Duration timeout) {
        String body = call(client, namespace, name, es, "GET", path, null, timeout);
        try {
            return JSON.readTree(body);
        } catch (Exception e) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Elasticsearch 响应无法解析");
        }
    }

    /** ECK 生成的口令：Secret {@code <名字>-es-elastic-user} 的 {@code elastic} 键。 */
    static String password(KubernetesClient client, String namespace, String name) {
        String secretName = name + ElasticsearchUserAdapter.ELASTIC_SECRET_SUFFIX;
        Secret secret = client.secrets().inNamespace(namespace).withName(secretName).get();
        if (secret == null || secret.getData() == null
                || secret.getData().get(ElasticsearchUserAdapter.BUILTIN) == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "找不到 Elasticsearch 的超管凭据 Secret：" + secretName);
        }
        return new String(Base64.getDecoder()
                .decode(secret.getData().get(ElasticsearchUserAdapter.BUILTIN)), StandardCharsets.UTF_8);
    }

    /**
     * 实例自己的 CA（PEM 的 Base64）。
     * <p>两个 Secret 都读出来交给 {@link ElasticsearchUserAdapter#caPem}：它会区分
     * 「确实没开 TLS」与「开了 TLS 但 CA 缺失」，后者直接报错而不是静默退回 http。
     */
    private static String caPemOf(KubernetesClient client, String namespace, String name) {
        Secret publicCerts = client.secrets().inNamespace(namespace)
                .withName(name + ElasticsearchUserAdapter.CA_SECRET_SUFFIX).get();
        Secret caKeyPair = client.secrets().inNamespace(namespace)
                .withName(name + ElasticsearchUserAdapter.CA_KEYPAIR_SUFFIX).get();
        return ElasticsearchUserAdapter.caPem(publicCerts, caKeyPair);
    }

    private static HttpClient httpClient(boolean https, String caPem, Duration timeout) throws Exception {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(timeout);
        if (https) {
            builder.sslContext(ElasticsearchUserAdapter.sslContext(caPem));
        }
        return builder.build();
    }

    // ================================================================== 纯解析（单测覆盖）

    /** {@code <名字>-es-http.<ns>.svc:9200}，协议跟着 CR 的 http.tls 走。 */
    static String baseUrl(boolean tls, String namespace, String name) {
        return (tls ? "https://" : "http://") + name + ElasticsearchUserAdapter.SERVICE_SUFFIX
                + "." + namespace + ".svc:9200";
    }

    /** `_cat/indices` 的行 → DTO。`_cat` 一律给字符串，缺失是 null 而不是 0。 */
    static List<EsIndexSummaryDTO> indicesFrom(JsonNode cat) {
        List<EsIndexSummaryDTO> out = new ArrayList<>();
        if (cat == null || !cat.isArray()) {
            return out;
        }
        for (JsonNode row : cat) {
            EsIndexSummaryDTO dto = new EsIndexSummaryDTO();
            dto.setName(text(row, "index"));
            dto.setHealth(text(row, "health"));
            dto.setStatus(text(row, "status"));
            dto.setPrimaries(integer(row, "pri"));
            dto.setReplicas(integer(row, "rep"));
            dto.setDocs(longValue(row, "docs.count"));
            dto.setStoreSize(blankToNull(text(row, "store.size")));
            dto.setCreatedAt(blankToNull(text(row, "creation.date.string")));
            out.add(dto);
        }
        out.sort((a, b) -> String.valueOf(a.getName()).compareTo(String.valueOf(b.getName())));
        return out;
    }

    /**
     * {@code GET /<index>} → 三段结构。
     * <p>索引不存在时 ES 回 404（由调用方报错），这里只处理「有响应但没这段」的情形。
     */
    static EsIndexDetailDTO detailFrom(String index, JsonNode body) {
        JsonNode one = body == null ? null : body.get(index);
        EsIndexDetailDTO dto = new EsIndexDetailDTO();
        dto.setName(index);
        // 只取指定索引的映射、设置和别名，缺失的段以空 JSON 对象展示。
        dto.setMapping(pretty(one == null ? null : one.get("mappings")));
        dto.setSettings(pretty(one == null ? null : one.get("settings")));
        // 别名连同各自的 filter 原样带出：那才是「这个别名看得见哪些文档」
        dto.setAliases(pretty(one == null ? null : one.get("aliases")));
        return dto;
    }

    /**
     * 逐行统计未分配的主分片，按索引汇总原因。没有符合条件的分片时返回 {@code null}。
     * <p>只统计索引名非空白、{@code prirep=p} 且 {@code state=UNASSIGNED} 的行。
     */
    static String redSummary(JsonNode shards) {
        if (shards == null || !shards.isArray()) {
            return null;
        }
        int unassignedPrimaryCount = 0;
        Map<String, String> byIndex = new LinkedHashMap<>();
        for (JsonNode row : shards) {
            if (!"p".equals(text(row, "prirep")) || !"UNASSIGNED".equals(text(row, "state"))) {
                continue;
            }
            String index = text(row, "index");
            if (index == null || index.isBlank()) {
                continue;
            }
            // 同一索引的多个主分片分别计数，展示时只列一次索引并保留首个原因。
            unassignedPrimaryCount++;
            String reason = blankToNull(text(row, "unassigned.reason"));
            byIndex.putIfAbsent(index, reason == null ? "原因未知" : reason);
        }
        if (byIndex.isEmpty()) {
            return null;
        }
        StringBuilder out = new StringBuilder().append(unassignedPrimaryCount).append(" 个主分片未分配：");
        int named = 0;
        for (Map.Entry<String, String> e : byIndex.entrySet()) {
            if (named == MAX_NAMED_INDICES) {
                out.append(" 等 ").append(byIndex.size()).append(" 个索引");
                break;
            }
            if (named > 0) {
                out.append("、");
            }
            out.append(e.getKey()).append("（").append(e.getValue()).append("）");
            named++;
        }
        return out.toString();
    }

    /** 索引名进路径：`+` 这类字符不编码会变成空格，`/` 会改变路径。 */
    static String encodeSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ================================================================== 内部

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> specOf(GenericKubernetesResource es) {
        Object spec = es.getAdditionalProperties() == null
                ? null : es.getAdditionalProperties().get("spec");
        return spec instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String pretty(JsonNode node) {
        if (node == null || node.isNull()) {
            return "{}";
        }
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String text(JsonNode row, String field) {
        JsonNode v = row.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static Integer integer(JsonNode row, String field) {
        String v = text(row, field);
        if (v == null || v.isBlank() || "-".equals(v)) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            // 数值格式不合法时按缺失值处理，不把它当成零。
            return null;
        }
    }

    private static Long longValue(JsonNode row, String field) {
        String v = text(row, field);
        if (v == null || v.isBlank() || "-".equals(v)) {
            return null;
        }
        try {
            return Long.valueOf(v.trim());
        } catch (NumberFormatException e) {
            // 数值格式不合法时按缺失值处理，不把它当成零。
            return null;
        }
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() || "-".equals(v) ? null : v;
    }
}
